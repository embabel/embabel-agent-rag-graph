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
import com.embabel.agent.rag.graph.test.DeterministicEmbeddingModel
import com.embabel.agent.rag.graph.test.SqliteTestDatabase
import com.embabel.agent.rag.ingestion.ChunkTransformer
import com.embabel.agent.rag.ingestion.ContentChunker
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.LeafSection
import com.embabel.agent.rag.model.MaterializedDocument
import com.embabel.common.ai.model.SpringAiEmbeddingService
import com.embabel.common.core.types.TextSimilaritySearchRequest
import org.drivine.autoconfigure.EnableDrivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.manager.GraphObjectManagerFactory
import org.drivine.manager.PersistenceManager
import org.drivine.manager.PersistenceManagerFactory
import org.drivine.manager.loadMatching
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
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
 * The unfiltered chunk search names `Chunk` alone, the label of its full-text index, so that on SQLite Drivine reads
 * BM25's corpus figures from those it keeps with the index rather than from every chunk's text (#99,
 * drivine-cypher-spec#1024). This holds it to the results of the search it replaced, of `ChunkNode`, which names
 * `ContentElement` too: the same chunks, in the same order, with the same scores, on the same store.
 */
@SpringBootTest(classes = [SqliteChunkTextSearchTest.Config::class])
@ActiveProfiles("sqlite")
class SqliteChunkTextSearchTest {

    @Configuration
    @Profile("sqlite")
    @EnableDrivine
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @EnableConfigurationProperties(GraphRagServiceProperties::class)
    class Config {
        @Bean
        @Primary
        fun dataSourceMap(): DataSourceMap = DataSourceMap(
            mapOf("graph" to ConnectionProperties(type = DatabaseType.SQLITE, databaseName = DB_FILE.toString())),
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
            embeddingService = SpringAiEmbeddingService("fake", "embabel", DeterministicEmbeddingModel()),
        )
    }

    @Autowired
    lateinit var gomStore: GraphObjectManagerStore

    @Autowired
    lateinit var factory: GraphObjectManagerFactory

    @Test
    fun `searching the chunk label alone finds what searching chunks as content elements found`() {
        gomStore.provision()
        (1..DOCUMENTS).forEach { n ->
            // Documents of different lengths, a common word at different frequencies, and words only some have, so
            // that the corpus's size and mean length weigh on each score.
            val text = buildString {
                repeat(n % 4 + 1) { append("Retrieval of chunks, document $n. ") }
                append("Adjacency and chunking matter here. ".repeat(n % 7 + 1))
                if (n % 10 == 0) append("A zephyr passes. ")
                if (n == DOCUMENTS / 2) append("Only one document names the quokka. ")
            }
            gomStore.writeAndChunkDocument(
                MaterializedDocument(
                    id = "doc-$n",
                    uri = "test://search/doc-$n",
                    title = "Document $n",
                    children = listOf(LeafSection(id = "leaf-$n", title = "Leaf", text = text, parentId = "doc-$n")),
                ),
            )
        }
        val gom = factory.stateless("graph")

        listOf(
            "retrieval" to 0.0,
            "retrieval" to 0.5,
            "zephyr" to 0.0,
            "quokka" to 0.0,
            "adjacency chunking" to 0.0,
            "retrieval zephyr" to 0.0,
            "absent" to 0.0,
        ).forEach { (query, threshold) ->
            val before = gom.loadMatching<ChunkNode>(query, TOP_K, threshold).map { it.value.id to it.score }
            val after = gomStore.textSearch(TextSimilaritySearchRequest(query, threshold, TOP_K), Chunk::class.java)
                .map { it.match.id to it.score }
            assertEquals(before.map { it.first }, after.map { it.first }, "chunks found for '$query' (threshold $threshold)")
            before.zip(after).forEach { (was, now) ->
                assertEquals(was.second, now.second, 1e-9, "score of ${was.first} for '$query' (threshold $threshold)")
            }
            if (query != "absent") assertTrue(after.isNotEmpty(), "'$query' finds a chunk")
        }
    }

    companion object {
        private const val DOCUMENTS = 40
        private const val TOP_K = 10

        internal val DB_FILE: Path = SqliteTestDatabase.newDatabaseFile()

        @JvmStatic
        @AfterAll
        fun removeDatabaseFile() = SqliteTestDatabase.cleanUp(DB_FILE)
    }
}
