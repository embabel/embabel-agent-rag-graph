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

import com.embabel.agent.rag.graph.model.ChunkNode
import com.embabel.agent.rag.graph.model.EntityNode
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.DefaultMaterializedContainerSection
import com.embabel.agent.rag.model.LeafSection
import com.embabel.agent.rag.model.MaterializedDocument
import com.embabel.agent.rag.service.ResultExpander
import com.embabel.common.core.types.SimilarityResult
import org.drivine.manager.GraphObjectManagerFactory
import org.drivine.manager.NodeRef
import org.drivine.manager.PersistenceManager
import org.drivine.query.QuerySpecification
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID

/**
 * Cross-engine executable **spec** for the retrieval paths — vector search, full-text search,
 * `reembedAll`, and context **expansion** — asserting behaviour, not implementation: "a full-text
 * search for a seeded token returns that chunk", "a vector search for a chunk's own text retrieves
 * it", "search still works after reembedAll", "expanding a chunk returns its neighbours". Behaviour transitively proves the index exists under the name the search binds:
 * a wrongly-named, absent, or unpopulated index makes the search throw or return nothing.
 *
 * The spec is written against the [RagStoreUnderTest] seam, so the **same** contract runs against
 * every engine — through the
 * [StatelessGraphObjectManager][org.drivine.manager.GraphObjectManager]-backed store — on each of Neo4j,
 * FalkorDB, and Memgraph. When the new store's column of that matrix is fully green it is a proven
 * drop-in for the old one.
 *
 * Requires a [DeterministicEmbeddingModel] so that identical text embeds identically — that is what
 * makes the vector-search assertion a real retrieval check rather than "it executed".
 */
abstract class AbstractRagSearchCharacterizationTest {

    protected val logger = LoggerFactory.getLogger(javaClass)

    /** The store under test, wired with a [DeterministicEmbeddingModel] and the engine's dialect. */
    protected abstract val store: RagStoreUnderTest

    /** The persistence manager for the same database, used only for test cleanup. */
    protected abstract val persistenceManager: PersistenceManager

    /** Human-readable engine name for messages. */
    protected abstract val engineName: String

    /**
     * Whether `@AfterEach` deletes this test's nodes. Default true. **Memgraph overrides to false**:
     * its HNSW vector index does not evict a `DETACH DELETE`d node (the stale entry survives even an
     * index recreate), so a later test's `vector_search` dereferences a tombstone and throws "get
     * properties from a deleted object". Every test uses fresh UUIDs, so simply *not* deleting on
     * Memgraph leaves the index holding only live nodes — the approach Drivine's own suite uses.
     */
    protected open val cleansUpByDeletion: Boolean = true

    /** Seeds what the store never writes itself, such as a chunk's `HAS_ENTITY` edge. */
    @Autowired
    private lateinit var gomFactory: GraphObjectManagerFactory

    private val trackedNodeIds = mutableListOf<String>()

    @BeforeEach
    fun provisionSchema() {
        trackedNodeIds.clear()
        // Provision up front: the indexes must exist before any search. Idempotent across tests.
        store.provision()
    }

    @AfterEach
    fun cleanUp() {
        if (cleansUpByDeletion && trackedNodeIds.isNotEmpty()) {
            persistenceManager.execute(
                QuerySpecification.withStatement("MATCH (n) WHERE n.id IN \$ids DETACH DELETE n")
                    .bind(mapOf("ids" to trackedNodeIds))
            )
        }
    }

    private fun track(vararg ids: String) = trackedNodeIds.addAll(ids)

    /**
     * Ingest a single-section document through the real public ingestion path
     * ([RagStoreUnderTest.writeAndChunkDocument]), which chunks *and embeds* the text. Returns the
     * persisted, embedded chunks.
     */
    protected fun seedDocument(text: String): List<Chunk> {
        val leafId = UUID.randomUUID().toString()
        val docId = UUID.randomUUID().toString()
        // The chunker derives chunk text from a leaf section's content (LeafSection.content == text),
        // so seed a leaf with real body text rather than a bare container section (which yields
        // empty-text chunks — a latent hole the count-only ingestion assertions never caught).
        val leaf = LeafSection(
            id = leafId,
            title = "Characterization Section",
            text = text,
            parentId = docId,
        )
        val doc = MaterializedDocument(
            id = docId,
            uri = "test://characterization-${engineName.lowercase()}-$docId",
            title = "Characterization Document",
            children = listOf(leaf),
        )
        track(docId, leafId)

        val chunkIds = store.writeAndChunkDocument(doc)
        track(*chunkIds.toTypedArray())

        val chunks = store.findAllChunksById(chunkIds).toList()
        assertTrue(chunks.isNotEmpty(), "[$engineName] ingestion should have produced at least one embedded chunk")
        assertTrue(
            chunks.any { it.text.isNotBlank() },
            "[$engineName] ingested chunk should carry non-empty text",
        )
        return chunks
    }

    /**
     * A distinctive word taken from the actual persisted chunk text — the chunker derives chunk text
     * from a leaf section's content, so rather than assume a specific token survives ingestion we
     * search for a word we can see is really in the indexed text. Matching a *seeded* chunk id is what
     * the assertion checks, so the word need only be present, not globally unique.
     */
    protected fun distinctiveTokenFrom(chunks: List<Chunk>): String =
        chunks.asSequence()
            .flatMap { Regex("[A-Za-z]{6,}").findAll(it.text).map { m -> m.value } }
            .firstOrNull()
            ?: error("[$engineName] no searchable word found in persisted chunk text: ${chunks.map { it.text.take(80) }}")

    @Suppress("UNCHECKED_CAST")
    private fun chunkOf(result: SimilarityResult<*>): Chunk = result.match as Chunk

    /**
     * Full-text (Lucene) indexes on all three engines populate **asynchronously** — a query issued
     * immediately after the write can miss the just-indexed node (vector indexes do not show this
     * lag). Poll briefly so the characterization is not flaky. Engine-agnostic: no `db.awaitIndexes`.
     */
    private fun textSearchWithRetry(
        token: String,
        attempts: Int = 40,
        delayMs: Long = 250,
    ): List<SimilarityResult<out Chunk>> {
        var last = emptyList<SimilarityResult<out Chunk>>()
        repeat(attempts) {
            last = store.textSearchChunks(token)
            if (last.isNotEmpty()) return last
            Thread.sleep(delayMs)
        }
        return last
    }

    /**
     * Seed a document long enough for the chunker to cut it into at least three chunks of one
     * container section, returned in `sequence_number` order — the chain sequence expansion walks.
     *
     * It goes through [RagStoreUnderTest.writeAndChunkDocument] rather than saving chunks by hand,
     * because the adjacency and parenthood **edges** expansion traverses are written by the store's
     * post-ingestion relationship pass. Hand-saved chunks carry the structural *properties* but no
     * edges, so expanding them returns the anchor alone — which is how #35 went unnoticed.
     */
    protected fun seedChunkChain(): List<Chunk> {
        val paragraph = { n: Int ->
            "Paragraph $n of the expansion characterization corpus. " +
                "It describes retrieval, chunking and adjacency at enough length that the chunker " +
                "cuts this document into several chunks rather than one. ".repeat(12)
        }
        val chunks = seedDocument((1..4).joinToString("\n\n") { paragraph(it) })
        val ordered = chunks.sortedBy { it.structure.sequenceNumber ?: 0 }
        assertTrue(
            ordered.size >= 3,
            "[$engineName] expansion spec needs a chain of at least 3 chunks; got ${ordered.size}",
        )
        return ordered
    }

    @Test
    fun `sequence expansion returns the chunk's neighbours in order`() {
        val chain = seedChunkChain()
        val anchor = chain[1]

        val window = store.expandResult(anchor.id, ResultExpander.Method.SEQUENCE, 1).map { it.id }

        assertEquals(
            listOf(chain[0].id, anchor.id, chain[2].id),
            window,
            "[$engineName] a plus/minus-one window around chunk 1 is chunks 0, 1, 2",
        )
    }

    @Test
    fun `sequence expansion widens with elementsToAdd`() {
        val chain = seedChunkChain()
        val anchor = chain[1]

        val window = store.expandResult(anchor.id, ResultExpander.Method.SEQUENCE, chain.size).map { it.id }

        assertEquals(
            chain.map { it.id },
            window,
            "[$engineName] a window wider than the chain returns the whole chain",
        )
    }

    @Test
    fun `zoom out returns the chunk's parent section`() {
        val chunk = seedChunkChain().first()

        val parents = store.expandResult(chunk.id, ResultExpander.Method.ZOOM_OUT, 1).map { it.id }

        assertEquals(
            listOf(chunk.parentId),
            parents,
            "[$engineName] zooming out of a chunk returns the section it was cut from",
        )
    }

    /** A document with a section inside a section, ingested through the public path. */
    private fun seedNestedDocument(): MaterializedDocument {
        val ids = List(5) { UUID.randomUUID().toString() }
        val (docId, introId, partId, firstId, secondId) = ids
        fun leaf(id: String, title: String, parent: String) =
            LeafSection(id = id, title = title, text = "$title has enough words to be a chunk of its own.", parentId = parent)
        val part = DefaultMaterializedContainerSection(
            id = partId,
            title = "Part",
            children = listOf(leaf(firstId, "First", partId), leaf(secondId, "Second", partId)),
            parentId = docId,
        )
        val doc = MaterializedDocument(
            id = docId,
            uri = "test://characterization-${engineName.lowercase()}-$docId",
            title = "Nested Document",
            children = listOf(leaf(introId, "Intro", docId), part),
        )
        track(*ids.toTypedArray())
        track(*store.writeAndChunkDocument(doc).toTypedArray())
        return doc
    }

    @Test
    fun `outline lists a document's sections in reading order`() {
        val doc = seedNestedDocument()

        val outline = store.outline(doc.uri)

        assertEquals(listOf("Intro", "Part", "First", "Second"), outline.map { it.title }, "[$engineName] reading order")
        assertEquals(listOf(1, 1, 2, 2), outline.map { it.depth }, "[$engineName] depth")
        assertEquals(listOf(true, false, true, true), outline.map { it.leaf }, "[$engineName] leaf or container")
    }

    @Test
    fun `short sections are chunked together, and that chunk is found by what holds them`() {
        val doc = seedNestedDocument()
        val outline = store.outline(doc.uri)
        // Whichever holds the chunk: the section the short ones sit in, or the document itself
        // when the whole of it is short enough to be one chunk.
        val holders = listOf(outline.single { it.title == "Part" }.id, doc.id)

        val shared = holders.flatMap { store.chunksOf(it) }

        assertTrue(shared.isNotEmpty(), "[$engineName] no chunk found under $holders")
        val text = shared.joinToString("\n") { it.text }
        assertTrue(text.contains("First has enough words"), "[$engineName] $text")
        assertTrue(text.contains("Second has enough words"), "[$engineName] $text")
        assertTrue(shared.all { it.structure.leafSectionId == null }, "[$engineName] a shared chunk names no leaf")
        val first = outline.single { it.title == "First" }
        assertTrue(store.chunksOf(first.id).isEmpty(), "[$engineName] no chunk is First's alone")
    }

    @Test
    fun `deleting a document removes its sections and chunks`() {
        val doc = seedNestedDocument()
        val kept = seedDocument("Another document entirely, which the delete must leave alone.")

        val result = store.deleteRootAndDescendants(doc.uri)

        assertTrue((result?.deletedCount ?: 0) >= 5, "[$engineName] the document, its four sections and its chunks: $result")
        assertTrue(store.outline(doc.uri).isEmpty(), "[$engineName] no sections left")
        assertEquals(kept.map { it.id }, store.findAllChunksById(kept.map { it.id }).map { it.id }, "[$engineName] the other document is untouched")
        assertEquals(null, store.deleteRootAndDescendants(doc.uri), "[$engineName] a second delete finds nothing")
    }

    // The store never writes HAS_ENTITY, so the edge is seeded. Cypher engines read it with a Cypher
    // statement, Oracle and Postgres through the object manager: the two branches of findChunksForEntity.
    @Test
    fun `findChunksForEntity returns the chunks related to the entity`() {
        val chunk = seedDocument("A chunk that mentions an entity.").first()
        val entityId = UUID.randomUUID().toString()
        track(entityId)
        val gom = gomFactory.stateless("graph")
        gom.save(EntityNode(id = entityId, name = "Entity"))
        gom.edges.relate(NodeRef(ChunkNode::class.java, chunk.id), NodeRef(EntityNode::class.java, entityId), "HAS_ENTITY")

        assertEquals(listOf(chunk.id), store.findChunksForEntity(entityId).map { it.id }, "[$engineName] the related chunk")
        assertTrue(store.findChunksForEntity(UUID.randomUUID().toString()).isEmpty(), "[$engineName] an unknown entity has none")
    }

    @Test
    fun `provision is idempotent`() {
        // @BeforeEach already provisioned once; a second call must not throw on any engine.
        store.provision()
    }

    @Test
    fun `full-text search retrieves a chunk by a rare seeded token`() {
        val chunks = seedDocument(
            "An introduction to graph retrieval covering embeddings, chunking and characterization. " +
                "This paragraph carries enough distinctive words to be found by a full-text search.",
        )
        val seededIds = chunks.map { it.id }.toSet()
        val token = distinctiveTokenFrom(chunks)

        val results = textSearchWithRetry(token)

        assertTrue(
            results.any { chunkOf(it).id in seededIds },
            "[$engineName] full-text search for '$token' should return a seeded chunk; got ${results.size} results",
        )
    }

    /*
     * The unfiltered search names Chunk alone and then reads the chunks it found (#99); it searched ChunkNode, which
     * names ContentElement too. Held here to the old search's chunks and scores on every engine, as
     * SqliteChunkTextSearchTest holds it at scale on SQLite. A word only this test writes, at a different count in
     * each chunk, so that other tests' chunks don't take part and the scores differ; compared as sets of chunk and
     * score, since engines may order equal scores either way.
     */
    @Test
    fun `full-text search finds the chunks and scores a search of chunks as content elements found`() {
        val token = "zq" + UUID.randomUUID().toString().filter { it.isLetter() }.take(8)
        val chain = seedDocument(
            (1..4).joinToString("\n\n") { n ->
                "Paragraph $n names ${"$token ".repeat(n)}among other words. " +
                    "It describes retrieval, chunking and adjacency at enough length that the chunker " +
                    "cuts this document into several chunks rather than one. ".repeat(12)
            },
        )
        val holding = chain.filter { token in it.text }.map { it.id }.toSet()
        assertTrue(holding.size > 1, "[$engineName] the token should be in several chunks; got ${holding.size}")
        // Wait until the index holds every one of them (full-text indexes populate asynchronously).
        for (attempt in 1..40) {
            if (store.textSearchChunks(token, 20).map { chunkOf(it).id }.toSet() == holding) break
            Thread.sleep(250)
        }

        val before = gomFactory.stateless("graph").loadMatching(ChunkNode::class.java, token, 20, 0.0)
            .associate { it.value.id to it.score }
        val after = store.textSearchChunks(token, 20).associate { chunkOf(it).id to it.score }

        assertEquals(holding, after.keys, "[$engineName] the chunks found")
        assertEquals(before.keys, after.keys, "[$engineName] the chunks the old search found")
        before.forEach { (id, score) -> assertEquals(score, after.getValue(id), 1e-9, "[$engineName] score of $id") }
    }

    @Test
    fun `vector search retrieves the semantically-identical chunk`() {
        val chunks = seedDocument(
            "Vector retrieval characterization body. This paragraph is embedded deterministically " +
                "so that querying with its own text returns it with similarity 1.0.",
        )
        val target = chunks.first()

        val results = store.vectorSearchChunks(target.text)

        assertTrue(
            results.any { chunkOf(it).id == target.id },
            "[$engineName] vector search for a chunk's own text should retrieve that chunk; got ${results.size} results",
        )
    }

    @Test
    fun `reembedAll rebuilds indexes and search still works`() {
        val chunks = seedDocument(
            "Content that will survive a re-embed. This paragraph mentions retrieval and embeddings " +
                "so it can be located again after the indexes are rebuilt.",
        )
        val token = distinctiveTokenFrom(chunks)

        // The migration re-points this at SchemaManager.recreateAll(...). Today it drops and recreates
        // the vector indexes and re-provisions. The behaviour we must preserve: it completes on every
        // engine (the current DROP INDEX is Neo4j-only — a known gap) and search works afterwards.
        val report = store.reembedAll()
        logger.info("[{}] reembedAll report: {}", engineName, report)

        val results = textSearchWithRetry(token)
        assertTrue(
            results.isNotEmpty(),
            "[$engineName] full-text search should still return results after reembedAll",
        )
    }
}
