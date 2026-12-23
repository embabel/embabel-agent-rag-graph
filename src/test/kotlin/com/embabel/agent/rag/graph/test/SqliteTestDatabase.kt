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
package com.embabel.agent.rag.graph.test

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Temp database files for the SQLite tests. SQLite is file-based, so a test needs no container —
 * only a path. Each test class takes its own file so the classes never share a store.
 *
 * The file and its WAL/`-shm` siblings are removed by deleting the whole temp directory the file
 * sits in. A test class calls [cleanUp] from `@AfterAll`, which JUnit runs even when a test fails;
 * a shutdown hook deletes any directory still around if a context never finished loading and the
 * `@AfterAll` was skipped. Between them no SQLite test ever leaves data behind.
 */
object SqliteTestDatabase {

    private val createdDirs = ConcurrentLinkedQueue<Path>()

    init {
        Runtime.getRuntime().addShutdownHook(Thread {
            createdDirs.forEach { dir -> runCatching { dir.toFile().deleteRecursively() } }
        })
    }

    /** A path to a not-yet-created database file in a fresh, empty temp directory. */
    fun newDatabaseFile(): Path {
        val dir = Files.createTempDirectory("embabel-rag-sqlite-")
        createdDirs.add(dir)
        return dir.resolve("graph.db")
    }

    /** Remove [databaseFile] and its siblings by deleting the temp directory that holds it. */
    fun cleanUp(databaseFile: Path) {
        runCatching { databaseFile.parent.toFile().deleteRecursively() }
    }
}
