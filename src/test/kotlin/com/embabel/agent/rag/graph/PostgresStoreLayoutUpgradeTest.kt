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

import com.embabel.agent.rag.graph.test.DeterministicEmbeddingModel
import com.embabel.agent.rag.ingestion.ChunkTransformer
import com.embabel.agent.rag.ingestion.ContentChunker
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.service.ResultExpander
import com.embabel.common.ai.model.SpringAiEmbeddingService
import com.embabel.common.core.types.TextSimilaritySearchRequest
import org.drivine.autoconfigure.EnableDrivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.connection.StoreLayoutException
import org.drivine.manager.GraphObjectManagerFactory
import org.drivine.manager.NonTransactionalPersistenceManager
import org.drivine.manager.PersistenceManager
import org.drivine.manager.PersistenceManagerFactory
import org.drivine.mapper.SubtypeRegistry
import org.drivine.migration.MigrationReport
import org.drivine.migration.StoreLayoutMigration
import org.drivine.query.QuerySpecification
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.EnableAspectJAutoProxy
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * A Postgres graph this module wrote on Drivine 0.5.0, in store layout 1, opened on the Drivine it builds on now.
 *
 * Drivine 0.5.0 writes the graph itself, in a JVM of its own on 0.5.0's classpath alone ([FIXTURE], run before the
 * Spring context starts), so the rows are those 0.5.0 writes and not this Drivine's idea of them. The upgrade is then
 * the one the README gives: the graph is refused until it is migrated, the migration is told what layout 1 can't
 * tell by [StoreLayoutDeclarations], and once migrated the store finds, searches and walks what 0.5.0 wrote, its
 * owner bringing the graph up to the current layout on first use.
 */
@SpringBootTest(classes = [PostgresStoreLayoutUpgradeTest.Config::class])
@ActiveProfiles("postgres-store-layout-050")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PostgresStoreLayoutUpgradeTest {

    @Configuration
    @Profile("postgres-store-layout-050")
    @EnableDrivine
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @EnableConfigurationProperties(GraphRagServiceProperties::class)
    class Config {
        @Bean
        @Primary
        fun dataSourceMap(): DataSourceMap = DataSourceMap(
            mapOf(
                "graph" to ConnectionProperties(
                    host = POSTGRES.host,
                    port = POSTGRES.getMappedPort(POSTGRES_PORT),
                    userName = USER,
                    password = PASSWORD,
                    type = DatabaseType.POSTGRES,
                    databaseName = DATABASE,
                    defaultGraphPath = GRAPH,
                )
            )
        )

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
            embeddingService = SpringAiEmbeddingService("fake", "embabel", EMBEDDINGS),
        )
    }

    @Autowired
    lateinit var store: GraphObjectManagerStore

    @Test
    fun `the graph 0_5_0 wrote is refused until it is migrated`() {
        val refusal = refused
        assertNotNull(refusal, "Drivine read a layout-1 graph holding this module's nodes without a migration")
        assertEquals(GRAPH, refusal!!.graph)
    }

    @Test
    fun `the migration moves it with the module's declarations`() {
        assertEquals(MigrationReport.Status.DRY_RUN, dryRun.status, "dry run: ${dryRun.message}")
        assertEquals(MigrationReport.Status.MIGRATED, migration.status, "migration: ${migration.message}")
        // A document, its chunks, and their HAS_PARENT and NEXT_CHUNK links, at the least.
        assertTrue(migration.tables.values.sumOf { it.rows } >= 1 + CHUNKS.size + CHUNKS.size + CHUNKS.size - 1) {
            "the migration read the rows 0.5.0 wrote: ${migration.tables}"
        }
        assertTrue(dryRun.kept.isEmpty() && dryRun.collisions.isEmpty()) { "nothing kept or colliding: $dryRun" }
    }

    @Test
    fun `the migrated store finds and searches what 0_5_0 wrote`() {
        store.provision()

        val chunks = store.findAllChunksById(CHUNKS.map { it.first }).associateBy { it.id }
        assertEquals(CHUNKS.map { it.first }.toSet(), chunks.keys)
        val first = chunks.getValue(CHUNKS.first().first)
        assertEquals(CHUNKS.first().second, first.text)
        assertEquals(DOCUMENT_ID, first.parentId)
        assertEquals(0, first.structure.sequenceNumber)
        assertEquals("fixture050", first.metadata["source"])

        val (id, text) = CHUNKS[1]
        val nearest = store.vectorSearch(
            TextSimilaritySearchRequest(text, 0.0, 3), Chunk::class.java,
        )
        assertEquals(id, nearest.first().match.id, "the chunk's own text, embedded by 0.5.0, ranks it first")
        assertTrue(nearest.first().score > 0.99, "a migrated embedding is the vector 0.5.0 saved: ${nearest.first().score}")

        val matched = store.textSearch(
            TextSimilaritySearchRequest("lighthouse", 0.0, 3), Chunk::class.java,
        )
        assertEquals(listOf(CHUNKS[0].first), matched.map { it.match.id })

        val window = store.expandResult(id, ResultExpander.Method.SEQUENCE, 1).map { it.id }
        assertEquals(CHUNKS.map { it.first }, window, "the NEXT_CHUNK chain 0.5.0 wrote")
        assertEquals(listOf(DOCUMENT_ID), store.expandResult(id, ResultExpander.Method.ZOOM_OUT, 1).map { it.id })
    }

    companion object {

        /** A graph of each run's own, so a reused container never holds one this test migrated before. */
        val GRAPH = "rag_layout_050_" + java.util.UUID.randomUUID().toString().take(8)
        const val DOCUMENT_ID = "doc-050"

        private const val POSTGRES_PORT = 5432
        private const val DATABASE = "rag"
        private const val USER = "rag"
        private const val PASSWORD = "rag"

        /**
         * A Postgres of this test's own, started by [writeWithDrivine050AndMigrate] and stopped by Testcontainers when
         * the run ends. The other Postgres tests' contexts stay cached on the shared container, holding their pools'
         * connections, so by the time this test runs in a full suite that one has none to spare for 0.5.0's writer.
         * The image is the shared container's: pgvector, which vector search wants.
         */
        private val POSTGRES: GenericContainer<*> by lazy {
            GenericContainer(DockerImageName.parse(System.getProperty("test.postgres.image") ?: "pgvector/pgvector:pg17"))
                .withExposedPorts(POSTGRES_PORT)
                .withEnv("POSTGRES_DB", DATABASE)
                .withEnv("POSTGRES_USER", USER)
                .withEnv("POSTGRES_PASSWORD", PASSWORD)
                // The image's first start runs its setup on a server of its own and stops it.
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2))
                .withStartupTimeout(Duration.ofMinutes(1))
                .apply { start() }
        }

        private fun jdbcUrl() = "jdbc:postgresql://${POSTGRES.host}:${POSTGRES.getMappedPort(POSTGRES_PORT)}/$DATABASE"

        val EMBEDDINGS = DeterministicEmbeddingModel()

        /** Each chunk's id and text, in order. */
        val CHUNKS = listOf(
            "chunk-050-a" to "The lighthouse keeper logs the passing ships each evening.",
            "chunk-050-b" to "Tides rise twice a day along the northern coast.",
            "chunk-050-c" to "Gulls nest on the cliffs above the harbour in spring.",
        )

        private val FIXTURE: File = File(checkNotNull(System.getProperty("store-layout-050.fixture")) {
            "Run by Maven, which sets store-layout-050.fixture and copies Drivine 0.5.0's classpath before the tests."
        })
        private val LIB: File = File(checkNotNull(System.getProperty("store-layout-050.lib")))

        var refused: StoreLayoutException? = null
        lateinit var dryRun: MigrationReport
        lateinit var migration: MigrationReport

        /** Write the graph with 0.5.0, then open and migrate it with this Drivine, before the context reads it. */
        @JvmStatic
        @BeforeAll
        fun writeWithDrivine050AndMigrate() {
            // Once a JVM: a rerun of a failed test runs this again, over the graph it has migrated already.
            if (::migration.isInitialized) return
            writeWithDrivine050()
            val provider = JdbcConnectionProvider.pooled(
                "layout-050", DatabaseType.POSTGRES, jdbcUrl(), USER, PASSWORD,
                graphName = GRAPH,
            )
            try {
                val pm = NonTransactionalPersistenceManager(provider, "layout-050", DatabaseType.POSTGRES, SubtypeRegistry())
                refused = runCatching { pm.query(QuerySpecification.withStatement("MATCH (n) RETURN count(n)")) }
                    .exceptionOrNull()
                    ?.let { generateSequence(it) { e -> e.cause }.filterIsInstance<StoreLayoutException>().firstOrNull() }
                val migrator = StoreLayoutMigration(provider)
                dryRun = migrator.migrate(StoreLayoutDeclarations.all(), dryRun = true)
                migration = migrator.migrate(StoreLayoutDeclarations.all())
            } finally {
                provider.end()
            }
        }

        private fun writeWithDrivine050() {
            check(LIB.isDirectory) { "No Drivine 0.5.0 classpath at $LIB: run the tests through Maven." }
            val chunks = File.createTempFile("chunks-050-", ".tsv").apply { deleteOnExit() }
            chunks.writeText(
                CHUNKS.joinToString("\n") { (id, text) -> "$id\t$text\t${EMBEDDINGS.embed(text).joinToString(",")}" },
            )
            val output = File.createTempFile("fixture-050-", ".log").apply { deleteOnExit() }
            val java = File(System.getProperty("java.home"), "bin/java").path
            val process = ProcessBuilder(
                java, "-cp", "${LIB.path}${File.separator}*", FIXTURE.path,
                jdbcUrl(), USER, PASSWORD, GRAPH, chunks.path,
            ).redirectErrorStream(true).redirectOutput(output).start()
            check(process.waitFor(5, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                "Drivine 0.5.0's writer didn't finish in 5 minutes: ${output.readText()}"
            }
            check(process.exitValue() == 0) { "Drivine 0.5.0's writer failed: ${output.readText()}" }
        }
    }
}
