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

    // An action naming another index is refused whole, not written to the path's index.
    Resp misrouted = call("POST", "/products/_bulk", """
        {"index": {"_index": "products", "_id": "5"}}
        {"vector": [0, 0, 1]}
        {"index": {"_index": "other", "_id": "6"}}
        {"vector": [0, 0, 1]}
        """);
    assertEquals(400, misrouted.status());
    assertTrue(misrouted.body().at("/error/reason").asText().contains("_index [other]"));
    assertEquals(404, call("GET", "/products/_doc/5", null).status());
    assertEquals(404, call("GET", "/products/_doc/6", null).status());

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
    assertTrue(stats.at("/metadata/estimated_bytes").asLong() > 0, stats.toString());
    JsonNode node = call("GET", "/_stats", null).body().at("/node/memory");
    assertTrue(node.at("/heap_used_bytes").asLong() > 0, node.toString());
    assertTrue(node.at("/vectors_hot_bytes").asLong() > 0, node.toString());
    assertEquals(stats.at("/metadata/estimated_bytes").asLong(),
        node.at("/metadata_estimated_bytes").asLong());

    assertEquals(1, call("GET", "/_cat/indices", null).body().size());
    assertEquals(200, call("DELETE", "/products", null).status());
  }

  @Test
  void backupApiCreatesVerifiesAndRestoresAsANewIndex() throws Exception {
    assertEquals(400, call("PUT", "/_backup/b1", "{}").status(), "disabled without --backup-dir");
    engine.setBackupDir(dir.resolve("backups"));
    call("PUT", "/products", "{\"dims\": 2}");
    for (int i = 0; i < 20; i++) {
      call("PUT", "/products/_doc/" + i, "{\"vector\": [" + i + ", 1], \"n\": " + i + "}");
    }
    Resp created = call("PUT", "/_backup/b1", "{\"indices\": [\"products\"]}");
    assertEquals(200, created.status(), String.valueOf(created.body()));
    assertEquals(20, created.body().at("/indices/products/docs").asInt());
    assertEquals(409, call("PUT", "/_backup/b1", "{}").status());
    assertEquals("b1", call("GET", "/_backup", null).body().at("/backups/0/name").asText());
    assertEquals(200, call("GET", "/_backup/b1", null).status());
    assertEquals(404, call("GET", "/_backup/nope", null).status());
    assertEquals(400, call("GET", "/_backup/..", null).status());
    assertEquals(400, call("POST", "/_backup/b1/_restore", "{\"index\": \"products\"}").status(),
        "restoring over the live index is refused");
    Resp restored = call("POST", "/_backup/b1/_restore",
        "{\"index\": \"products\", \"as\": \"products-copy\"}");
    assertEquals(200, restored.status(), String.valueOf(restored.body()));
    assertEquals(20, call("GET", "/products-copy/_count", null).body().get("count").asInt());

    JsonNode health = call("GET", "/_health", null).body();
    assertEquals("green", health.get("status").asText());
    assertEquals(0, health.get("unavailable_indices").asInt());
    assertTrue(call("GET", "/_stats", null).body().at("/node/disk/free_bytes").asLong() > 0);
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

  @Test
  void servesTheWebConsole() throws Exception {
    HttpRequest root = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + "/"))
        .header("Accept", "text/html").build();
    HttpResponse<String> r = http.send(root, HttpResponse.BodyHandlers.ofString());
    assertEquals(302, r.statusCode());
    assertEquals("/_ui/", r.headers().firstValue("Location").orElse(""));

    for (String asset : new String[] {"/_ui/", "/_ui/app.js", "/_ui/charts.js", "/_ui/styles.css"}) {
      HttpResponse<String> a = http.send(HttpRequest.newBuilder(
          URI.create("http://127.0.0.1:" + api.port() + asset)).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(200, a.statusCode(), asset);
      assertFalse(a.body().isEmpty(), asset);
    }
    HttpResponse<String> html = http.send(HttpRequest.newBuilder(
        URI.create("http://127.0.0.1:" + api.port() + "/_ui/")).build(), HttpResponse.BodyHandlers.ofString());
    assertTrue(html.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
    assertEquals(404, call("GET", "/_ui/../pom.xml", null).status());
    assertEquals(404, call("GET", "/_ui/missing.js", null).status());
    // without Accept: text/html, "/" stays the Elasticsearch-style info endpoint
    assertEquals("vse", call("GET", "/", null).body().get("name").asText());
  }

  @Test
  void demoCatalogueIsSearchable() throws Exception {
    Resp demo = call("POST", "/_demo/products", "{\"n\": 600, \"dims\": 16, \"type\": \"hnsw\"}");
    assertEquals(200, demo.status(), String.valueOf(demo.body()));
    assertEquals(600, demo.body().get("docs").asInt());
    Resp doc = call("GET", "/demo-products/_doc/p7", null);
    assertEquals(16, doc.body().get("_source").get("vector").size());
    String category = doc.body().get("_source").get("category").asText();
    Resp hits = call("POST", "/demo-products/_search", "{\"knn\": {\"query_vector\": "
        + doc.body().get("_source").get("vector") + ", \"k\": 5}, \"filter\": {\"term\": {\"category\": \""
        + category + "\"}}, \"profile\": true}");
    assertEquals(5, hits.body().get("hits").get("hits").size());
    assertEquals("p7", hits.body().get("hits").get("hits").get(0).get("_id").asText());
    hits.body().get("hits").get("hits").forEach(h ->
        assertEquals(category, h.get("_source").get("category").asText()));
  }

  @Test
  void hnswExplorerBuildsAndTracesASearch() throws Exception {
    // searching before any graph exists is a state conflict, not a bad request
    assertEquals(409, call("POST", "/_viz/hnsw/search", "{\"x\": 0.5, \"y\": 0.5}").status());
    Resp g = call("POST", "/_viz/hnsw/build", "{\"n\": 400, \"m\": 6}");
    assertEquals(200, g.status());
    assertEquals(400, g.body().get("points").size());
    assertEquals(400, g.body().get("attr").size());
    assertTrue(g.body().get("edges").get(0).size() > 400);
    Resp s = call("POST", "/_viz/hnsw/search", "{\"x\": 0.3, \"y\": 0.6, \"k\": 5, \"ef\": 40}");
    assertEquals(5, s.body().get("hits").size());
    assertEquals(s.body().get("scored").asInt(), countScored(s.body().get("trace")));
    assertTrue(s.body().get("recall").asDouble() >= 0.8);
    Resp f = call("POST", "/_viz/hnsw/search",
        "{\"x\": 0.3, \"y\": 0.6, \"k\": 5, \"filter_fraction\": 0.2}");
    java.util.Set<Integer> pass = new java.util.HashSet<>();
    f.body().get("filter_matches").forEach(n -> pass.add(n.asInt()));
    f.body().get("hits").forEach(h -> assertTrue(pass.contains(h.asInt())));
  }

  private static int countScored(JsonNode trace) {
    int c = 0;
    for (JsonNode step : trace) {
      c += step.get(2).asInt();
    }
    return c;
  }

  @Test
  void benchmarkJobsRunAndReportRows() throws Exception {
    Resp defaults = call("GET", "/_bench/_defaults", null);
    assertTrue(defaults.body().get("limits").get("cores").asInt() >= 1);
    assertEquals(400, call("POST", "/_bench", "{\"n\": 999999999}").status());

    Resp job = call("POST", "/_bench", """
        {"n": 1500, "dims": 8, "queries": 20, "k": 5, "ef_search": [10, 40], "nprobes": [4],
         "quantizations": ["int8"], "selectivities": [0.1], "strategies": ["auto", "two_hop"]}
        """);
    assertEquals(202, job.status(), String.valueOf(job.body()));
    String id = job.body().get("id").asText();
    JsonNode view = null;
    for (int i = 0; i < 600; i++) {
      view = call("GET", "/_bench/" + id, null).body();
      String status = view.get("status").asText();
      if (!status.equals("running") && !status.equals("queued")) {
        break;
      }
      Thread.sleep(100);
    }
    assertEquals("done", view.get("status").asText(), String.valueOf(view.get("error")));
    // exact + 2 HNSW ef + 1 IVF int8 nprobe + 2 filter strategies
    assertEquals(6, view.get("rows").size());
    JsonNode first = view.get("rows").get(0);
    assertEquals("Exact", first.get("series").asText());
    assertEquals(1.0, first.get("recall").asDouble(), 1e-9);
    assertTrue(first.get("qps").asDouble() > 0);
    assertTrue(first.has("scored_per_query") && first.has("hot_mb") && first.has("p99_ms"));
    assertEquals(id, call("GET", "/_bench", null).body().get("jobs").get(0).get("id").asText());
    assertEquals(404, call("GET", "/_bench/nope", null).status());
  }

  /**
   * Regression: with Nagle's algorithm on, each keep-alive request waited ~40 ms for a delayed
   * ACK. A tiny search over loopback must take a few milliseconds, not tens.
   */
  @Test
  void keepAliveSearchesAreNotDelayedByNagle() throws Exception {
    call("PUT", "/lat", "{\"dims\": 32}");
    StringBuilder vec = new StringBuilder("[");
    for (int i = 0; i < 32; i++) {
      vec.append(i == 0 ? "" : ",").append(Math.sin(i));
    }
    vec.append(']');
    for (int i = 0; i < 50; i++) {
      call("PUT", "/lat/_doc/" + i, "{\"vector\": " + vec + ", \"n\": " + i + "}");
    }
    String query = "{\"knn\": {\"query_vector\": " + vec + ", \"k\": 5}}";
    for (int i = 0; i < 20; i++) {
      call("POST", "/lat/_search", query); // warm up the JIT and the connection
    }
    long[] lat = new long[31];
    for (int i = 0; i < lat.length; i++) {
      long t0 = System.nanoTime();
      assertEquals(200, call("POST", "/lat/_search", query).status());
      lat[i] = System.nanoTime() - t0;
    }
    java.util.Arrays.sort(lat);
    double medianMs = lat[lat.length / 2] / 1e6;
    assertTrue(medianMs < 25, "median keep-alive search took " + medianMs + " ms");
  }
}
