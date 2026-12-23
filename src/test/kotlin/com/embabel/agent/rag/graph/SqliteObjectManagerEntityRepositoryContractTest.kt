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
import com.embabel.agent.rag.service.NamedEntityDataRepository
import com.embabel.common.ai.model.SpringAiEmbeddingService
import org.drivine.autoconfigure.EnableDrivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.manager.GraphObjectManagerFactory
import org.drivine.manager.PersistenceManager
import org.drivine.manager.PersistenceManagerFactory
import org.drivine.test.SqlCypherFixtures
import org.junit.jupiter.api.AfterAll
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.EnableAspectJAutoProxy
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import org.springframework.test.context.ActiveProfiles
import java.nio.file.Path

/** The entity contract, held against [GraphObjectManagerEntityRepository] on SQLite. */
@SpringBootTest(classes = [SqliteObjectManagerEntityRepositoryContractTest.Config::class])
@ActiveProfiles("sqlite")
class SqliteObjectManagerEntityRepositoryContractTest : AbstractNamedEntityRepositoryContractTest() {

    @Configuration
    @Profile("sqlite")
    @EnableDrivine
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @EnableConfigurationProperties(GraphRagServiceProperties::class)
    class Config {
        @Bean
        @Primary
        fun dataSourceMap(): DataSourceMap = DataSourceMap(
            mapOf(
                "graph" to ConnectionProperties(
                    type = DatabaseType.SQLITE,
                    databaseName = DB_FILE.toString(),
                )
            )
        )

        @Bean("graph")
        fun persistenceManager(factory: PersistenceManagerFactory): PersistenceManager = factory.get("graph")
    }

    @Autowired
    @Qualifier("graph")
    lateinit var sqlite: PersistenceManager

    // The contract's fixtures are Cypher, which SQLite does not speak: they are worked out over the graph.
    override val persistenceManager: PersistenceManager by lazy { SqlCypherFixtures.over(sqlite) }

    @Autowired
    lateinit var factory: GraphObjectManagerFactory

    @Autowired
    lateinit var properties: GraphRagServiceProperties

    override val repository: NamedEntityDataRepository by lazy {
        val embeddings = SpringAiEmbeddingService("fake", "embabel", DeterministicEmbeddingModel())
        GraphObjectManagerEntityRepository(
            gom = factory.stateless("graph"),
            properties = properties,
            dataDictionary = dictionary,
            embeddingService = embeddings,
            entitySchema = EntitySchemaProvisioner(sqlite, properties, { embeddings }),
        )
    }

    companion object {
        internal val DB_FILE: Path = SqliteTestDatabase.newDatabaseFile()

        @JvmStatic
        @AfterAll
        fun removeDatabaseFile() = SqliteTestDatabase.cleanUp(DB_FILE)
    }
}
