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
import com.embabel.agent.rag.graph.model.ContainerSectionNode
import com.embabel.agent.rag.graph.model.DocumentNode
import com.embabel.agent.rag.graph.model.EntityNode
import com.embabel.agent.rag.graph.model.LeafSectionNode
import org.drivine.migration.Declaration
import org.drivine.migration.StoreLayoutMigration

/**
 * What Drivine's store layout migration must be told of this module's nodes, to move a Postgres, Oracle or SQLite graph
 * written in store layout 1 (this module on Drivine 0.7.0 or earlier, 0.5.0 included) to the layout Drivine reads now.
 *
 * Layout 1 can't tell a float that is a whole number from an integer, so the migration is told, label by label,
 * which properties hold floats: the embeddings of chunks and entities. Each is read off the fragment the store saves,
 * so a new float or temporal field of a fragment in [SAVED_FRAGMENTS] is declared with no change here.
 *
 * A property bag's values are not declared: a chunk's, a document's or a section's `metadata.` properties, and an
 * entity's own properties, and the properties of an entity relationship (declared under its relationship type), are
 * whatever the application put there. One that holds floats or dates is declared by the application, beside these:
 *
 * ```kotlin
 * val report = StoreLayoutMigration(provider).migrate(
 *     StoreLayoutDeclarations.all() + Declaration("Chunk", "metadata.score", Kind.FLOAT),
 * )
 * ```
 *
 * Neo4j, Memgraph and FalkorDB hold values natively and have no store layout.
 *
 * @see <a href="https://github.com/liberation-data/drivine4j/blob/main/docs/19-migrating-a-store-layout.md">Migrating a store layout</a>
 */
object StoreLayoutDeclarations {

    /** The fragments the stores save: each node this module writes is one of them. A new saved fragment goes here. */
    internal val SAVED_FRAGMENTS = listOf(
        DocumentNode::class,
        ContainerSectionNode::class,
        LeafSectionNode::class,
        ChunkNode::class,
        EntityNode::class,
    )

    /** The declarations of every node this module writes, each once. */
    @JvmStatic
    fun all(): List<Declaration> =
        SAVED_FRAGMENTS.flatMap { StoreLayoutMigration.declarationsOf(it.java) }.distinct()
}
