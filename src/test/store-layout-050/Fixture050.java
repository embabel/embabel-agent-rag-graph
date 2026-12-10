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

import org.drivine.connection.DatabaseType;
import org.drivine.connection.JdbcConnectionProvider;
import org.drivine.manager.NonTransactionalPersistenceManager;
import org.drivine.mapper.SubtypeRegistry;
import org.drivine.query.CypherStatement;
import org.drivine.query.QuerySpecification;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes a document and its chunks as this module stored them on Drivine 0.5.0, in store layout 1: the graph
 * PostgresStoreLayoutUpgradeTest opens with the Drivine the module now builds on. Run on Drivine 0.5.0's classpath
 * alone (see this folder's pom.xml), as a single-file program: {@code java -cp <lib>/* Fixture050.java ...}.
 *
 * <p>The nodes carry the labels and the properties GraphObjectManagerStore's saves wrote: the content labels, the
 * structural snake_case properties, the embedding as a list of floats and the {@code metadata.} property bag; the
 * chunks link to their document by HAS_PARENT and to each other by NEXT_CHUNK. The schema is what provision() made
 * then for the id lookups and the entity constraint.
 *
 * <p>Usage: {@code <jdbc url> <user> <password> <graph> <chunks file>}, the chunks file a line for each chunk, in
 * order: its id, its text and its embedding's comma-separated values, separated by tabs.
 */
public class Fixture050 {

    public static void main(String[] args) throws Exception {
        String url = args[0], user = args[1], password = args[2], graph = args[3];
        List<String[]> chunks = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(args[4]))) {
            if (!line.isBlank()) chunks.add(line.split("\t"));
        }

        JdbcConnectionProvider provider = JdbcConnectionProvider.pooled(
            "fixture050", DatabaseType.POSTGRES, url, user, password, null, null, null, null, graph);
        NonTransactionalPersistenceManager pm =
            new NonTransactionalPersistenceManager(provider, "fixture050", DatabaseType.POSTGRES, new SubtypeRegistry());

        pm.getIndexes().ensureRange("ContentElement", "id");
        pm.getIndexes().ensureRange("Chunk", "id");
        pm.getConstraints().ensureUnique("Entity", "id");

        cypher(pm,
            "CREATE (:ContentElement:Document:ContentRoot {id: $id, uri: $uri, title: $title, " +
                "ingestionTimestamp: $at, `metadata.source`: $source})",
            Map.of("id", "doc-050", "uri", "https://example.org/layout-050", "title", "Written by Drivine 0.5.0",
                "at", 1765324800000L, "source", "fixture050"));

        for (int i = 0; i < chunks.size(); i++) {
            String[] chunk = chunks.get(i);
            List<Double> embedding = new ArrayList<>();
            for (String value : chunk[2].split(",")) embedding.add(Double.parseDouble(value));
            Map<String, Object> params = new HashMap<>();
            params.put("id", chunk[0]);
            params.put("text", chunk[1]);
            params.put("parentId", "doc-050");
            params.put("title", "Written by Drivine 0.5.0");
            params.put("sequence", (long) i);
            params.put("total", (long) chunks.size());
            params.put("embedding", embedding);
            params.put("source", "fixture050");
            cypher(pm,
                "MATCH (d:ContentElement {id: $parentId}) " +
                    "CREATE (c:ContentElement:Chunk {id: $id, text: $text, urtext: $text, parentId: $parentId, " +
                    "root_document_id: $parentId, root_document_title: $title, sequence_number: $sequence, " +
                    "chunk_index: $sequence, total_chunks: $total, embedding: $embedding, `metadata.source`: $source})" +
                    "-[:HAS_PARENT]->(d)",
                params);
            if (i > 0) {
                cypher(pm,
                    "MATCH (a:Chunk {id: $previous}), (b:Chunk {id: $id}) CREATE (a)-[:NEXT_CHUNK]->(b)",
                    Map.of("previous", chunks.get(i - 1)[0], "id", chunk[0]));
            }
        }

        provider.end();
        System.out.println("wrote " + graph);
    }

    private static void cypher(NonTransactionalPersistenceManager pm, String statement, Map<String, Object> params) {
        pm.execute(QuerySpecification.withStatement(new CypherStatement(statement)).bind(params));
    }
}
