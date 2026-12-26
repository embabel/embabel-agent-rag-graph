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
import com.embabel.agent.rag.graph.test.SqliteTestDatabase
import com.embabel.agent.rag.ingestion.ChunkTransformer
import com.embabel.agent.rag.ingestion.ContentChunker
import com.embabel.common.ai.model.SpringAiEmbeddingService
import org.drivine.autoconfigure.EnableDrivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.manager.GraphObjectManagerFactory
import org.drivine.manager.PersistenceManager
import org.drivine.manager.PersistenceManagerFactory
import org.drivine.query.QuerySpecification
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
 * Storing a document reads its chunks by their document (`createInternalRelationships`), and on SQLite an index serves
 * that read only where it is declared on the chunk label itself: the one on `ContentElement (root_document_id, ordinal)`
 * is a partial index of that label, which a read naming the chunk label alone can't use, so every chunk in the store was
 * read for each document stored (#91). This holds that read, on a provisioned store, to SQLite's plan searching an index.
 */
@SpringBootTest(classes = [SqliteChunkDocumentIndexTest.Config::class])
@ActiveProfiles("sqlite")
class SqliteChunkDocumentIndexTest {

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
    lateinit var persistenceManager: PersistenceManager

    @Test
    fun `reading a document's chunks searches an index of the chunk label, not every node`() {
        gomStore.provision()
        // The read createInternalRelationships makes through the object manager, as Cypher: the chunk label alone,
        // matched by its document.
        val plan = persistenceManager.plan(
            QuerySpecification
                .withStatement("MATCH (c:Chunk) WHERE c.root_document_id = \$id RETURN c.id")
                .bind(mapOf("id" to "doc-1")),
        )
        assertTrue(
            plan.lines.any { it.startsWith("SEARCH") && USES_INDEX in it } && plan.lines.none { it.startsWith("SCAN") },
            "SQLite's plan for a document's chunks: ${plan.lines} ${plan.none ?: ""}",
        )
    }

    companion object {
        // A search of an index, covering or not (SQLite says COVERING when the index alone answers the read).
        private val USES_INDEX = Regex("USING (COVERING )?INDEX")

        internal val DB_FILE: Path = SqliteTestDatabase.newDatabaseFile()

        @JvmStatic
        @AfterAll
        fun removeDatabaseFile() = SqliteTestDatabase.cleanUp(DB_FILE)
    }
}
