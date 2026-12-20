package io.vse.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vse.engine.SearchEngine;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HttpApiTest {

  @TempDir
  Path dir;

  private SearchEngine engine;
  private HttpApi api;
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();

  record Resp(int status, JsonNode body) {}

  @BeforeEach
  void start() throws Exception {
    engine = new SearchEngine(dir, 1 << 20);
    api = new HttpApi(engine, "127.0.0.1", 0);
    api.start();
  }

  @AfterEach
  void stop() throws Exception {
    api.close();
    engine.close();
  }

  Resp call(String method, String path, String body) throws Exception {
    HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + path))
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body))
        .header("Content-Type", "application/json").build();
    HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
    return new Resp(r.statusCode(), r.body().isEmpty() ? null : json.readTree(r.body()));
  }

  @Test
  void endToEndElasticsearchStyleWorkflow() throws Exception {
    assertEquals(200, call("PUT", "/products", """
        {"dims": 3, "similarity": "cosine", "index": {"type": "hnsw", "m": 8, "ef_construction": 50}}
        """).status());
    assertEquals(400, call("PUT", "/products", "{\"dims\": 3}").status());

    assertEquals(201, call("PUT", "/products/_doc/1", """
        {"vector": [1, 0, 0], "text": "red running shoes", "category": "shoes", "price": 80}
        """).status());

    Resp bulk = call("POST", "/products/_bulk", """
        {"index": {"_id": "2"}}
        {"vector": [0.9, 0.1, 0], "text": "blue trail shoes", "category": "shoes", "price": 120}
        {"index": {"_id": "3"}}
        {"vector": [0, 1, 0], "text": "red cotton shirt", "category": "shirts", "price": 25}
        {"index": {"_id": "4"}}
        {"vector": [1, 2], "text": "wrong dims"}
        {"delete": {"_id": "nope"}}
        """);
    assertEquals(200, bulk.status());
    assertTrue(bulk.body().get("errors").asBoolean());
    assertEquals(400, bulk.body().get("items").get(2).get("index").get("status").asInt());

    Resp knn = call("POST", "/products/_search", """
        {"knn": {"query_vector": [1, 0.05, 0], "k": 2, "num_candidates": 10}, "profile": true}
        """);
    assertEquals(200, knn.status());
    assertEquals("1", knn.body().at("/hits/hits/0/_id").asText());
    assertEquals("2", knn.body().at("/hits/hits/1/_id").asText());
    assertTrue(knn.body().at("/profile/knn_strategy").asText().startsWith("hnsw"));

    Resp filtered = call("POST", "/products/_search", """
        {"knn": {"query_vector": [1, 0, 0], "k": 5,
                 "filter": {"bool": {"must": [{"range": {"price": {"lt": 100}}}]}}}}
        """);
    assertEquals(2, filtered.body().at("/hits/hits").size()); // docs 1 and 3

    Resp hybrid = call("POST", "/products/_search", """
        {"knn": {"query_vector": [0, 1, 0], "k": 3}, "query": {"match": {"text": "red"}},
         "rank": {"rrf": {"rank_constant": 20}}, "size": 2}
        """);
    assertEquals("3", hybrid.body().at("/hits/hits/0/_id").asText());

    Resp text = call("POST", "/products/_search", """
        {"query": {"match": {"text": "shoes"}}, "filter": {"term": {"category": "shoes"}}, "_source": false}
        """);
    assertEquals(2, text.body().at("/hits/hits").size());
    assertTrue(text.body().at("/hits/hits/0/_source").isMissingNode());

    assertEquals(200, call("GET", "/products/_doc/2", null).status());
    assertEquals(200, call("DELETE", "/products/_doc/2", null).status());
    assertEquals(404, call("GET", "/products/_doc/2", null).status());
    assertEquals(200, call("POST", "/products/_flush", null).status());
    assertEquals(200, call("POST", "/products/_forcemerge", null).status());
    JsonNode stats = call("GET", "/products/_stats", null).body();
    assertEquals(2, stats.at("/docs/count").asInt());
    assertEquals(0, stats.at("/docs/deleted").asInt());

    assertEquals(1, call("GET", "/_cat/indices", null).body().size());
    assertEquals(200, call("DELETE", "/products", null).status());
  }

  @Test
  void errorsUseElasticsearchShape() throws Exception {
    Resp missing = call("POST", "/nope/_search", "{}");
    assertEquals(404, missing.status());
    assertEquals("index_not_found_exception", missing.body().at("/error/type").asText());

    call("PUT", "/i", "{\"dims\": 2}");
    Resp bad = call("POST", "/i/_search", "{\"knn\": {\"query_vector\": [1, 2, 3], \"k\": 1}}");
    assertEquals(400, bad.status());
    assertFalse(bad.body().at("/error/reason").asText().isEmpty());

    Resp malformed = call("POST", "/i/_search", "{not json");
    assertEquals(400, malformed.status());
    assertEquals("parse_exception", malformed.body().at("/error/type").asText());

    assertEquals(400, call("POST", "/i/_search", "{\"query\": {\"match\": {\"title\": \"x\"}}}").status());
    assertEquals("green", call("GET", "/_health", null).body().get("status").asText());
  }
}
