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
package com.embabel.agent.rag.graph.model

import org.drivine.annotation.FullTextIndex
import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId

/**
 * A chunk's text under `Chunk` alone, the one label its full-text index is of: what the unfiltered chunk search finds
 * chunks by, before reading the chunks it found as [ChunkNode]s.
 *
 * A search of [ChunkNode] names `ContentElement` too, and on SQLite Drivine then works BM25's corpus figures out by
 * reading the text of every chunk at each search; for a search of the index's one label it reads the figures it keeps
 * with the index (drivine-cypher-spec#1024). Every chunk is a `ContentElement`, so both search the same chunks (#99).
 */
@NodeFragment(labels = ["Chunk"])
data class ChunkTextFragment(
    @NodeId val id: String,
    @FullTextIndex val text: String,
)
