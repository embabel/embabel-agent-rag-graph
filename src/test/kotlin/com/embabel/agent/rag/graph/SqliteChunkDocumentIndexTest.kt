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
import java.sql.DriverManager

/**
 * Storing a document reads its chunks by their document (`createInternalRelationships`), and on SQLite an index serves
 * that read only where it is declared on the chunk label itself: the one on `ContentElement (root_document_id, ordinal)`
 * is a partial index of that label, which a read naming the chunk label alone can't use, so every chunk in the store was
 * read for each document stored (#91). This holds the provisioned store to an index of the chunk label over
 * `root_document_id`, read from SQLite's own catalog.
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
    lateinit var properties: GraphRagServiceProperties

    @Test
    fun `the provisioned store keeps an index of the chunk label over its document`() {
        gomStore.provision()
        val chunkLabel = "\"${properties.chunkNodeName}\""
        val indexes = DriverManager.getConnection("jdbc:sqlite:$DB_FILE").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT sql FROM sqlite_master WHERE type = 'index' AND sql IS NOT NULL").use { rows ->
                    generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
                }
            }
        }
        assertTrue(
            indexes.any { "root_document_id" in it && chunkLabel in it && "ordinal" !in it },
            "an index of $chunkLabel over root_document_id, among: ${indexes.filter { "root_document_id" in it }}",
        )
    }

    companion object {
        internal val DB_FILE: Path = SqliteTestDatabase.newDatabaseFile()

        @JvmStatic
        @AfterAll
        fun removeDatabaseFile() = SqliteTestDatabase.cleanUp(DB_FILE)
    }
}
