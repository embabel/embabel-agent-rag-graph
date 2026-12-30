/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.agent.rag.graph

import com.embabel.agent.core.DataDictionary
import com.embabel.agent.filter.PropertyFilter
import com.embabel.agent.rag.graph.model.ChunkNode
import com.embabel.agent.rag.graph.model.EntityNode
import com.embabel.agent.rag.graph.test.DeterministicEmbeddingModel
import com.embabel.agent.rag.graph.test.SqliteTestDatabase
import com.embabel.agent.rag.graph.test.StatementCapturingDataSource
import com.embabel.agent.rag.ingestion.ChunkTransformer
import com.embabel.agent.rag.ingestion.ContentChunker
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.DefaultMaterializedContainerSection
import com.embabel.agent.rag.model.LeafSection
import com.embabel.agent.rag.model.MaterializedDocument
import com.embabel.agent.rag.model.NamedEntityData
import com.embabel.agent.rag.model.RelationshipDirection
import com.embabel.agent.rag.model.SimpleNamedEntityData
import com.embabel.agent.rag.service.RelationshipData
import com.embabel.agent.rag.service.ResultExpander
import com.embabel.agent.rag.service.RetrievableIdentifier
import com.embabel.common.ai.model.SpringAiEmbeddingService
import com.embabel.common.core.types.TextSimilaritySearchRequest
import org.drivine.autoconfigure.EnableDrivine
import org.drivine.connection.ConnectionProvider
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.manager.GraphObjectManagerFactory
import org.drivine.manager.NodeRef
import org.drivine.manager.PersistenceManager
import org.drivine.manager.PersistenceManagerFactory
import org.drivine.mapper.SubtypeRegistry
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.EnableAspectJAutoProxy
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import org.springframework.test.context.ActiveProfiles
import java.nio.file.Path

/**
 * Every statement the store sends SQLite while it does its usual work, on a store holding enough documents for a scan
 * to matter, is held to SQLite's plan finding its rows of the graph through an index: no `SCAN` of the node or
 * relationship table, unless the statement is on [EXPECTED_SCANS], which says why it reads every row it names (#99).
 *
 * #91 and #97 were each a read that scanned every node of a label, and went unnoticed because tests check results, not
 * plans, and their stores are small. [SqliteChunkDocumentIndexTest] and [SqliteContentRootUriIndexTest] pin those two
 * reads; this finds the next one, whichever read it is.
 *
 * The statements are taken off the JDBC connections Drivine runs them on ([StatementCapturingDataSource]), those its
 * SQL functions run included, with the values bound to them; each is asked `EXPLAIN QUERY PLAN` with those values. A
 * foreign key's cascade is not in any plan: [deleting a node finds its relationships by an index] holds that one.
 */
@SpringBootTest(classes = [SqliteStoreQueryPlansTest.Config::class])
@ActiveProfiles("sqlite")
class SqliteStoreQueryPlansTest {

    @Configuration
    @Profile("sqlite")
    @EnableDrivine
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @EnableConfigurationProperties(GraphRagServiceProperties::class)
    class Config {
        // No datasource is built from properties: the one connection provider is the bean below, whose connections
        // are watched. A bean named as a datasource is the one Drivine registers under that name.
        @Bean
        @Primary
        fun dataSourceMap(): DataSourceMap = DataSourceMap(emptyMap())

        @Bean(destroyMethod = "close")
        fun capturing(): StatementCapturingDataSource =
            StatementCapturingDataSource(JdbcConnectionProvider.sqlite(name = "graph", path = DB_FILE.toString()).nativeDriver)

        @Bean("graphProvider")
        fun connectionProvider(capturing: StatementCapturingDataSource, subtypes: SubtypeRegistry): ConnectionProvider =
            JdbcConnectionProvider(name = "graph", type = DatabaseType.SQLITE, dataSource = capturing, subtypeRegistry = subtypes)

        @Bean("graph")
        fun persistenceManager(factory: PersistenceManagerFactory): PersistenceManager = factory.get("graph")

        @Bean
        fun gomStore(
            factory: GraphObjectManagerFactory,
            persistenceManager: PersistenceManager,
            properties: GraphRagServiceProperties,
        ): GraphObjectManagerStore = GraphObjectManagerStore(
            gom = factory.stateless("graph"),
            persistenceManager = persistenceManager,
            properties = properties,
            chunkerConfig = ContentChunker.Config(),
            chunkTransformer = ChunkTransformer.NO_OP,
            embeddingService = EMBEDDINGS,
        )

        @Bean
        fun entityRepository(
            factory: GraphObjectManagerFactory,
            persistenceManager: PersistenceManager,
            properties: GraphRagServiceProperties,
        ): GraphObjectManagerEntityRepository = GraphObjectManagerEntityRepository(
            gom = factory.stateless("graph"),
            properties = properties,
            dataDictionary = DataDictionary.fromClasses("plans", ContractPerson::class.java),
            embeddingService = EMBEDDINGS,
            entitySchema = EntitySchemaProvisioner(persistenceManager, properties, { EMBEDDINGS }),
        )
    }

    @Autowired
    lateinit var gomStore: GraphObjectManagerStore

    @Autowired
    lateinit var entities: GraphObjectManagerEntityRepository

    @Autowired
    lateinit var capturing: StatementCapturingDataSource

    @Autowired
    lateinit var factory: GraphObjectManagerFactory

    /** What one operation sent SQLite. */
    private class Operation(val name: String, val statements: List<StatementCapturingDataSource.Ran>)

    /** A statement whose plan scans a table of the graph. */
    private data class Scan(val operation: String, val table: String, val sql: String, val plan: List<String>) {
        override fun toString() = "[$operation] scans $table:\n    ${sql.take(1_000)}${if (sql.length > 1_000) " …" else ""}\n    plan: $plan"
    }

    @Test
    fun `every read of the store searches an index of the graph, not a scan of it`() {
        gomStore.provision()
        val seeded = (1..DOCUMENTS).map { seedDocument(it) }
        val target = seeded[DOCUMENTS / 2]
        val doc = target.document
        val chunkIds = gomStore.findAllChunksById(seeded.flatMap { it.chunkIds }).map { it.id }
        val someChunk = gomStore.findAllChunksById(target.chunkIds).sortedBy { it.structure.sequenceNumber ?: 0 }[1]
        val entityId = "entity-plans-1"
        val gom = factory.stateless("graph")
        gom.save(EntityNode(id = entityId, name = "Entity"))
        gom.edges.relate(
            NodeRef(ChunkNode::class.java, someChunk.id),
            NodeRef(EntityNode::class.java, entityId),
            "HAS_ENTITY",
        )
        assertTrue(chunkIds.size > DOCUMENTS, "seeded ${chunkIds.size} chunks")

        val operations = listOf(
            run("save a document, chunk and embed it") { seedDocument(DOCUMENTS + 1) },
            run("findById: a document") { gomStore.findById(doc.id) },
            run("findById: a chunk") { gomStore.findById(someChunk.id) },
            run("findAllChunksById") { gomStore.findAllChunksById(target.chunkIds) },
            run("existsRootWithUri") { gomStore.existsRootWithUri(doc.uri) },
            run("findContentRootByUri") { gomStore.findContentRootByUri(doc.uri) },
            run("outline") { gomStore.outline(doc.uri) },
            run("chunksOf: a leaf section") { gomStore.chunksOf(target.leafIds.first()) },
            run("chunksOf: a container section") { gomStore.chunksOf(target.partId) },
            run("count: chunks") { gomStore.count(Chunk::class.java, null) },
            run("count: chunks by metadata") { gomStore.count(Chunk::class.java, PropertyFilter.Eq("source", "plans")) },
            run("info") { gomStore.info() },
            run("findAll: documents") { gomStore.findAll(MaterializedDocument::class.java) },
            run("textSearch") { gomStore.textSearch(TextSimilaritySearchRequest("retrieval", 0.0, 5), Chunk::class.java) },
            run("textSearchWithFilter") {
                gomStore.textSearchWithFilter(
                    TextSimilaritySearchRequest("retrieval", 0.0, 5), Chunk::class.java, PropertyFilter.Eq("source", "plans"), null,
                )
            },
            run("vectorSearch") { gomStore.vectorSearch(TextSimilaritySearchRequest("retrieval", 0.0, 5), Chunk::class.java) },
            run("vectorSearchWithFilter") {
                gomStore.vectorSearchWithFilter(
                    TextSimilaritySearchRequest("retrieval", 0.0, 5), Chunk::class.java, PropertyFilter.Eq("source", "plans"), null,
                )
            },
            run("expandResult: sequence") { gomStore.expandResult(someChunk.id, ResultExpander.Method.SEQUENCE, 1) },
            run("expandResult: zoom out") { gomStore.expandResult(someChunk.id, ResultExpander.Method.ZOOM_OUT, 1) },
            run("findChunksForEntity") { gomStore.findChunksForEntity(entityId) },
            run("deleteRootAndDescendants") { gomStore.deleteRootAndDescendants(doc.uri) },
            run("entity: save") {
                entities.save(entity("person-1"))
                entities.save(entity("person-2"))
            },
            run("entity: findById") { entities.findById("person-1") },
            run("entity: createRelationship") {
                entities.createRelationship(
                    RetrievableIdentifier("person-1", PERSON), RetrievableIdentifier("person-2", PERSON), RelationshipData("KNOWS"),
                )
            },
            run("entity: mergeRelationship") {
                entities.mergeRelationship(
                    RetrievableIdentifier("person-1", PERSON), RetrievableIdentifier("person-2", PERSON), RelationshipData("KNOWS"),
                )
            },
            run("entity: findRelated") {
                entities.findRelated(RetrievableIdentifier("person-1", PERSON), "KNOWS", RelationshipDirection.OUTGOING)
            },
            run("entity: findByLabel") { entities.findByLabel(PERSON) },
            run("entity: textSearch") { entities.textSearch(TextSimilaritySearchRequest("person", 0.0, 5), null, null) },
            run("entity: vectorSearch") { entities.vectorSearch(TextSimilaritySearchRequest("person", 0.0, 5), null, null) },
            run("entity: delete") { entities.delete("person-2") },
        )

        val tables = graphTables()
        val scans = operations.flatMap { operation ->
            operation.statements.filter { it.isPlanned() }.distinctBy { it.sql }.flatMap { ran ->
                val plan = planOf(ran)
                scannedTables(plan, ran.sql, tables).map { Scan(operation.name, it, ran.sql.trim().replace(WHITESPACE, " "), plan) }
            }
        }
        assertTrue(
            operations.all { it.statements.isNotEmpty() },
            "each operation sent SQLite a statement: ${operations.filter { it.statements.isEmpty() }.map { it.name }}",
        )
        // The writes run their statements inside Drivine's SQL functions, seen only while the data source's own
        // registration of them is the one SQLite calls: if a Drivine upgrade renames one or changes its arity, the
        // writes' statements go unseen, and this says so rather than passing on the reads alone.
        listOf("save a document, chunk and embed it", "deleteRootAndDescendants", "entity: save").forEach { name ->
            assertTrue(
                operations.single { it.name == name }.statements.any { it.nested && it.isPlanned() },
                "[$name] ran no statement inside Drivine's SQL functions: are StatementCapturingDataSource's still Drivine's?",
            )
        }
        val unexpected = scans.filter { scan -> EXPECTED_SCANS.none { it.covers(scan) } }
        assertTrue(
            unexpected.isEmpty(),
            "${unexpected.size} statements scan a table of the graph (of ${operations.sumOf { it.statements.size }} run):\n" +
                unexpected.joinToString("\n"),
        )
        // An expected scan no longer seen is one fixed, here or in Drivine: its entry goes, so the next one is caught.
        val gone = EXPECTED_SCANS.filter { expected -> scans.none { expected.covers(it) } }
        assertTrue(gone.isEmpty(), "expected scans no longer seen, to take off EXPECTED_SCANS: $gone")
    }

    @Test
    fun `deleting a node finds its relationships by an index`() {
        gomStore.provision()
        // A node's relationships go with it by the relationship table's foreign keys, each a lookup SQLite makes
        // inside the delete, and in no plan. Each is served by an index that leads with the key's column, or the
        // delete of each node reads every relationship in the store.
        val keys = capturing.unwatchedConnection().use { connection ->
            graphTables().flatMap { table ->
                val keys = connection.prepareStatement("SELECT \"from\" FROM pragma_foreign_key_list(?)").use { statement ->
                    statement.setString(1, table)
                    statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
                }
                val leading = connection.prepareStatement(
                    "SELECT ii.name FROM pragma_index_list(?) il JOIN pragma_index_info(il.name) ii WHERE ii.seqno = 0",
                ).use { statement ->
                    statement.setString(1, table)
                    statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toSet() }
                }
                keys.map { Triple(table, it, it in leading) }
            }
        }
        assertTrue(keys.isNotEmpty(), "the relationship table has foreign keys to its nodes")
        assertTrue(keys.all { it.third }, "foreign keys with no index leading with their column: ${keys.filterNot { it.third }}")
    }

    private fun run(name: String, operation: () -> Unit): Operation {
        capturing.clear()
        capturing.recording = true
        try {
            operation()
        } finally {
            capturing.recording = false
        }
        return Operation(name, capturing.statements)
    }

    private data class Seeded(
        val document: MaterializedDocument,
        val leafIds: List<String>,
        val partId: String,
        val chunkIds: List<String>,
    )

    /** A document with a leaf, and a container section holding two leaves, ingested through the public path. */
    private fun seedDocument(n: Int): Seeded {
        val docId = "doc-$n"
        val partId = "part-$n"
        val leaf = { id: String, title: String, parent: String ->
            LeafSection(
                id = id,
                title = title,
                text = "$title of document $n: retrieval, chunking and adjacency, at enough length to be cut. ".repeat(20),
                parentId = parent,
                metadata = mapOf("source" to "plans"),
            )
        }
        val leaves = listOf(leaf("intro-$n", "Intro", docId), leaf("first-$n", "First", partId), leaf("second-$n", "Second", partId))
        val part = DefaultMaterializedContainerSection(
            id = partId,
            title = "Part",
            children = leaves.drop(1),
            parentId = docId,
        )
        val document = MaterializedDocument(
            id = docId,
            uri = "test://plans/$docId",
            title = "Document $n",
            children = listOf(leaves.first(), part),
        )
        return Seeded(document, leaves.map { it.id }, partId, gomStore.writeAndChunkDocument(document))
    }

    private fun entity(id: String): NamedEntityData = SimpleNamedEntityData(
        id = id,
        uri = null,
        name = id,
        description = "about $id",
        labels = setOf(PERSON),
        properties = emptyMap(),
    )

    /** A statement SQLite plans: a read or a write of rows, not a pragma, a transaction's edge or a schema change. */
    private fun StatementCapturingDataSource.Ran.isPlanned(): Boolean =
        sql.replace(LEADING_COMMENTS, "").take(7).uppercase().let { start -> PLANNED.any { start.startsWith(it) } }

    /** SQLite's plan for [ran], with the values it ran with: one line per step, as `EXPLAIN QUERY PLAN` gives it. */
    private fun planOf(ran: StatementCapturingDataSource.Ran): List<String> = capturing.unwatchedConnection().use { connection ->
        connection.prepareStatement("EXPLAIN QUERY PLAN ${ran.sql}").use { statement ->
            ran.parameters.forEach { (index, value) -> statement.setObject(index, value) }
            statement.executeQuery().use { rows ->
                generateSequence { if (rows.next()) rows.getString("detail") else null }.toList()
            }
        }
    }

    /**
     * The tables of the graph: the one its nodes are rows of (a `nid`, its `labels`, its `props`) and the one its
     * relationships are (a `src`, a `dst`, a `type`), found by their columns rather than by the names the store's layout
     * gives them. The others are the full-text indexes' and the store's own bookkeeping, small or searched otherwise.
     */
    private fun graphTables(): Set<String> = capturing.unwatchedConnection().use { connection ->
        val tables = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rows ->
                generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
            }
        }
        tables.filter { table ->
            val columns = connection.prepareStatement("SELECT name FROM pragma_table_info(?)").use { statement ->
                statement.setString(1, table)
                statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toSet() }
            }
            columns.containsAll(listOf("nid", "labels", "props")) || columns.containsAll(listOf("src", "dst", "type"))
        }.toSet()
    }

    companion object {
        private const val DOCUMENTS = 30

        private val PERSON = ContractPerson::class.java.simpleName

        private val PLANNED = listOf("SELECT", "WITH", "INSERT", "UPDATE", "DELETE", "REPLACE")

        private val EMBEDDINGS = SpringAiEmbeddingService("fake", "embabel", DeterministicEmbeddingModel())

        /**
         * A step of a plan that reads every row of what it names: `SCAN x`, or `SCAN TABLE x` before SQLite 3.36, with or
         * without `USING [COVERING] INDEX i` (a walk of a whole index is a scan all the same); or a search of an
         * automatic index, which SQLite builds for the statement by reading every row of the table.
         */
        private val SCAN = Regex("""^(?:SCAN (?:TABLE )?(\S+)|SEARCH (?:TABLE )?(\S+) USING AUTOMATIC)""")

        private val WHITESPACE = Regex("""\s+""")

        private val LEADING_COMMENTS = Regex("""^(?:\s+|/\*.*?\*/|--[^\n]*\n)*""", RegexOption.DOT_MATCHES_ALL)

        /** Which tables of [tables] a plan scans: by name, or by the alias [sql] gives one. */
        internal fun scannedTables(plan: List<String>, sql: String, tables: Set<String>): Set<String> {
            val aliases = tables.flatMap { table ->
                Regex("""(?i)(?<![\w.])"?${Regex.escape(table)}"?\s+(?:AS\s+)?(\w+)""").findAll(sql)
                    .map { it.groupValues[1] }
                    .filter { it.uppercase() !in SQL_WORDS }
                    .map { it to table } + (table to table)
            }.toMap()
            return plan.mapNotNull { line -> SCAN.find(line.trim())?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } }
                .mapNotNull { aliases[it] }.toSet()
        }

        private val SQL_WORDS = setOf(
            "WHERE", "ON", "JOIN", "LEFT", "INNER", "CROSS", "USING", "SET", "VALUES", "GROUP", "ORDER", "LIMIT", "UNION",
            "INDEXED", "NOT", "AND", "OR", "SELECT", "FROM", "WITH", "AS", "RETURNING", "DEFAULT",
        )

        /**
         * A statement that reads every row of [table] it names, and why. It is told by the [operation] that sends it and a
         * piece of its SQL, [sql], so another statement of the same operation that scans is still caught.
         *
         * To add one, when the test names a scan the store cannot avoid: take the operation's name and the table as the
         * failure gives them, a piece of the SQL that only that statement has (not one the operation's other reads share),
         * and say why the scan is wanted or whose fix it waits on. An entry whose scan stops is reported, to be removed.
         */
        private data class ExpectedScan(val operation: String, val table: String, val sql: String, val why: String) {
            fun covers(scan: Scan) = scan.operation == operation && scan.table == table && sql in scan.sql
        }

        private const val NODES = "drivine_node"
        private const val RELATIONSHIPS = "drivine_edge"

        private const val COUNT = "SELECT COUNT(*) FROM"
        private const val COUNTS = "A count of a label reads each of its nodes, off the label's index: SQLite keeps no count of rows."
        private const val LISTING = "A listing of every node of a label reads each of them, off the label's index."
        private const val VECTORS =
            "Vector search on SQLite is exact: each vector of the label is compared with the query's (no ANN index, see the README)."
        private const val CATCH_UP =
            "Drivine's full-text catch-up, the first search after a write: it joins the index's queue to the nodes by scanning " +
                "the label rather than looking each queued node up by its id (drivine-cypher-spec#1023)."
        private const val BM25 =
            "Drivine's BM25 scoring works out the corpus's size and mean length by reading the text of every node of the " +
                "labels at each search, where they are more than the index's one label: the filtered search names " +
                "ContentElement as well as Chunk, as its filters resolve against ChunkNode (drivine-cypher-spec#1024)."
        private const val CASCADE =
            "Drivine's delete cascade: SQLite's plan for its walk of HAS_PARENT reads the nodes and relationships it joins " +
                "rather than following the walk by id (drivine4j#1039)."

        private val EXPECTED_SCANS: List<ExpectedScan> = listOf(
            ExpectedScan("count: chunks", NODES, COUNT, COUNTS),
            ExpectedScan("count: chunks by metadata", NODES, COUNT, "$COUNTS A filter on a metadata key has no index to search."),
            ExpectedScan("info", NODES, COUNT, COUNTS),
            ExpectedScan("findAll: documents", NODES, "SELECT json_patch", LISTING),
            ExpectedScan("entity: findByLabel", NODES, "SELECT json_patch", LISTING),
            ExpectedScan("vectorSearch", NODES, "drivine_similarity(", VECTORS),
            ExpectedScan("vectorSearchWithFilter", NODES, "drivine_similarity(", VECTORS),
            ExpectedScan("entity: vectorSearch", NODES, "drivine_similarity(", VECTORS),
            ExpectedScan("textSearch", NODES, "INSERT INTO drivine_t2_", CATCH_UP),
            ExpectedScan("entity: textSearch", NODES, "INSERT INTO drivine_t2_", CATCH_UP),
            ExpectedScan("textSearchWithFilter", NODES, "AVG(l.len)", BM25),
            ExpectedScan("deleteRootAndDescendants", NODES, "COUNT(DISTINCT beyond_.nid)", CASCADE),
            ExpectedScan("deleteRootAndDescendants", RELATIONSHIPS, "COUNT(DISTINCT beyond_.nid)", CASCADE),
            ExpectedScan("deleteRootAndDescendants", NODES, "drivine_delete(", CASCADE),
        )

        internal val DB_FILE: Path = SqliteTestDatabase.newDatabaseFile()

        @JvmStatic
        @AfterAll
        fun removeDatabaseFile() = SqliteTestDatabase.cleanUp(DB_FILE)
    }
}
