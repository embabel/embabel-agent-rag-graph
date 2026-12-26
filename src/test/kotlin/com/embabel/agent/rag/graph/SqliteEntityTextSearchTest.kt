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
import com.embabel.agent.rag.filter.EntityFilter
import com.embabel.agent.rag.graph.test.DeterministicEmbeddingModel
import com.embabel.agent.rag.graph.test.SqliteTestDatabase
import com.embabel.agent.rag.model.NamedEntityData
import com.embabel.agent.rag.model.SimpleNamedEntityData
import com.embabel.agent.rag.service.NamedEntityDataRepository
import com.embabel.common.ai.model.SpringAiEmbeddingService
import com.embabel.common.core.types.TextSimilaritySearchRequest
import org.drivine.autoconfigure.EnableDrivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.manager.GraphObjectManagerFactory
import org.drivine.manager.PersistenceManager
import org.drivine.manager.PersistenceManagerFactory
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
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
import java.util.UUID

/**
 * Entity full-text search on SQLite, through [GraphObjectManagerEntityRepository.textSearch], which
 * runs on Drivine's `loadMatching` and so answers on every store — this is the portability win of
 * issue #73, for the store that has no server and no Cypher.
 *
 * The repository contract ([SqliteObjectManagerEntityRepositoryContractTest]) already shows that a
 * search on SQLite finds entities by a word and honours the filters. This adds what dice's
 * `FuzzyNameCandidateSearcher` leans on and a threshold-0.0 contract test cannot show: that results
 * come back ranked, with scores Drivine has normalised into `(0, 1]`, and that the threshold gates
 * them. No container: SQLite is one file, removed when the class finishes.
 */
@SpringBootTest(classes = [SqliteEntityTextSearchTest.Config::class])
@ActiveProfiles("sqlite")
class SqliteEntityTextSearchTest {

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

    @Autowired
    lateinit var factory: GraphObjectManagerFactory

    @Autowired
    lateinit var properties: GraphRagServiceProperties

    private val dictionary: DataDictionary = DataDictionary.fromClasses("sqlite-text-search")

    private val repository: NamedEntityDataRepository by lazy {
        val embeddings = SpringAiEmbeddingService("fake", "embabel", DeterministicEmbeddingModel())
        GraphObjectManagerEntityRepository(
            gom = factory.stateless("graph"),
            properties = properties,
            dataDictionary = dictionary,
            embeddingService = embeddings,
            entitySchema = EntitySchemaProvisioner(sqlite, properties, { embeddings }),
        )
    }

    // A label and ids unique to each test, so nothing depends on a clean file. The store is one file
    // shared by the class's tests, and full-text matching is on a word, so a word one test shares with
    // another (here "Symphony") would match the other's leftovers: each test removes what it wrote.
    private lateinit var tag: String
    private val savedIds = mutableListOf<String>()

    @BeforeEach
    fun newTag() {
        tag = "t${UUID.randomUUID().toString().replace("-", "").take(10)}"
        savedIds.clear()
    }

    @AfterEach
    fun removeSaved() = savedIds.forEach { repository.delete(it) }

    private fun save(entity: NamedEntityData): NamedEntityData {
        savedIds += entity.id
        return repository.save(entity)
    }

    private fun band(id: String, name: String, properties: Map<String, Any> = emptyMap()): NamedEntityData =
        SimpleNamedEntityData(
            id = id,
            uri = null,
            name = name,
            description = "about $id",
            labels = setOf("Band$tag"),
            properties = properties,
            metadata = emptyMap(),
            linkedDomainType = null,
        )

    @Test
    fun `results come back ranked, with normalised scores in the unit interval, best first`() {
        // "strong" shares both query words; "weak" shares only one, so it must score lower.
        val strong = "strong-$tag"
        val weak = "weak-$tag"
        save(band(strong, name = "The $tag Symphony Orchestra"))
        save(band(weak, name = "The $tag Choir"))

        val found = repository.textSearch(TextSimilaritySearchRequest("$tag Symphony", 0.0, 10))

        assertEquals(
            listOf(strong, weak), found.map { it.match.id },
            "the entity matching both query words ranks above the one matching only '$tag'",
        )
        found.forEach {
            assertTrue(it.score > 0.0 && it.score <= 1.0, "score normalised into (0, 1]: ${it.match.id}=${it.score}")
        }
        assertTrue(found[0].score >= found[1].score, "ranked by score, best first: ${found.map { it.score }}")
    }

    @Test
    fun `the threshold gates out results that score below it`() {
        val strong = "strong-$tag"
        val weak = "weak-$tag"
        save(band(strong, name = "The $tag Symphony Orchestra"))
        save(band(weak, name = "The $tag Choir"))

        // Read the scores the store actually gives, then cut just above the weaker one. Expressed
        // against real normalised scores rather than a hard-coded magnitude, so it holds whatever the
        // store's scale, and shows the gate is on the normalised score, not a relative rank.
        val unfiltered = repository.textSearch(TextSimilaritySearchRequest("$tag Symphony", 0.0, 10))
        assertEquals(2, unfiltered.size, "both match before the threshold gates")
        val weakScore = unfiltered.single { it.match.id == weak }.score
        val strongScore = unfiltered.single { it.match.id == strong }.score
        assertTrue(strongScore > weakScore, "the two differ, so a threshold can sit between them")
        val threshold = (strongScore + weakScore) / 2.0

        val gated = repository.textSearch(TextSimilaritySearchRequest("$tag Symphony", threshold, 10))

        assertEquals(listOf(strong), gated.map { it.match.id }, "only the entity scoring above the threshold survives")
    }

    @Test
    fun `a label filter narrows the search to entities with the label`() {
        val kept = "kept-$tag"
        val dropped = "dropped-$tag"
        save(band(kept, name = "$tag one"))
        // Same query word, but under a different label, so the entity filter must drop it.
        save(
            SimpleNamedEntityData(
                id = dropped, uri = null, name = "$tag two", description = "about $dropped",
                labels = setOf("Venue$tag"), properties = emptyMap(), metadata = emptyMap(), linkedDomainType = null,
            )
        )

        val found = repository.textSearch(
            TextSimilaritySearchRequest(tag, 0.0, 10),
            entityFilter = EntityFilter.HasAnyLabel(setOf("Band$tag")),
        )

        assertEquals(listOf(kept), found.map { it.match.id })
    }

    @Test
    fun `a property filter narrows the search to entities whose property matches`() {
        val kept = "kept-$tag"
        val dropped = "dropped-$tag"
        save(band(kept, name = "$tag one", properties = mapOf("city" to "Vienna")))
        save(band(dropped, name = "$tag two", properties = mapOf("city" to "Berlin")))

        val found = repository.textSearch(
            TextSimilaritySearchRequest(tag, 0.0, 10),
            metadataFilter = PropertyFilter.Eq("city", "Vienna"),
        )

        assertEquals(listOf(kept), found.map { it.match.id })
    }

    companion object {
        internal val DB_FILE: Path = SqliteTestDatabase.newDatabaseFile()

        @JvmStatic
        @AfterAll
        fun removeDatabaseFile() = SqliteTestDatabase.cleanUp(DB_FILE)
    }
}
