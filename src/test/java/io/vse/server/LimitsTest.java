package io.vse.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vse.bench.BenchmarkSpec;
import io.vse.engine.SearchEngine;
import io.vse.server.security.Security;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class LimitsTest {

  private SearchEngine engine;
  private HttpApi api;
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();

  record Resp(int status, JsonNode body, HttpResponse<String> raw) {}

  void start(Limits limits) throws Exception {
    engine = SearchEngine.inMemory();
    api = new HttpApi(engine, "127.0.0.1", 0, Security.open(), limits);
    api.start();
    assertEquals(200, call("PUT", "/i", "{\"dims\": 2}").status());
  }

  @AfterEach
  void stop() throws Exception {
    if (api != null) {
      api.close();
      engine.close();
    }
  }

  Resp call(String method, String path, String body) throws Exception {
    HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + path))
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body))
        .header("Content-Type", "application/json").build();
    HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
    JsonNode n = r.body().startsWith("{") ? json.readTree(r.body()) : null;
    return new Resp(r.statusCode(), n, r);
  }

  static final String SEARCH = "{\"knn\": {\"query_vector\": [1, 0], \"k\": 1}}";

  @Test
  void requestSizeAndBulkSizeAreCapped() throws Exception {
    start(Limits.defaults().withBodyBytes(4096));
    Resp big = call("PUT", "/i/_doc/1", "{\"vector\": [1, 0], \"pad\": \"" + "x".repeat(10_000) + "\"}");
    assertEquals(413, big.status());
    assertEquals(201, call("PUT", "/i/_doc/1", "{\"vector\": [1, 0]}").status());
    stop();

    Limits fewOps = new Limits(1 << 20, 3, 8, 4, 100, 100, 100, 32, 200, 1024, 1.0, 0, 0, 30,
        1000, 1000, 8, 8000, 10, 5, 100);
    start(fewOps);
    String four = "{\"index\":{\"_id\":\"a\"}}\n{\"vector\":[1,0]}\n".repeat(4);
    Resp r = call("POST", "/i/_bulk", four);
    assertEquals(413, r.status(), String.valueOf(r.body()));
    assertEquals(0, call("GET", "/i/_count", null).body().get("count").asInt(), "nothing applied");
  }

  @Test
  void searchesBeyondTheConcurrencyLimitGet429WithRetryAfter() throws Exception {
    start(Limits.defaults().withConcurrency(2, 2, 50));
    call("PUT", "/i/_doc/1", "{\"vector\": [1, 0]}");
    assertEquals(200, call("POST", "/i/_search", SEARCH).status());
    api.searchSlots().acquire(2); // two searches "running"
    try {
      Resp r = call("POST", "/i/_search", SEARCH);
      assertEquals(429, r.status());
      assertEquals("es_rejected_execution_exception", r.body().at("/error/type").asText());
      assertEquals("1", r.raw().headers().firstValue("Retry-After").orElse(""));
      assertEquals(200, call("GET", "/i/_doc/1", null).status(), "reads outside search still served");
    } finally {
      api.searchSlots().release(2);
    }
    assertEquals(200, call("POST", "/i/_search", SEARCH).status(), "slots are returned");
  }

  @Test
  void heapCircuitBreakerPausesWritesButNotReads() throws Exception {
    start(Limits.defaults().withHeapLimit(0.9));
    call("PUT", "/i/_doc/1", "{\"vector\": [1, 0]}");
    api.setHeapProbe(() -> 0.97);
    Resp w = call("PUT", "/i/_doc/2", "{\"vector\": [0, 1]}");
    assertEquals(429, w.status());
    assertEquals("circuit_breaking_exception", w.body().at("/error/type").asText());
    assertEquals(429, call("POST", "/i/_bulk", "{\"index\":{}}\n{\"vector\":[1,1]}\n").status());
    assertEquals(429, call("PUT", "/j", "{\"dims\": 2}").status());
    assertEquals(429, call("POST", "/_bench", "{}").status());
    assertEquals(200, call("POST", "/i/_search", SEARCH).status());
    assertEquals(200, call("DELETE", "/i/_doc/1", null).status(), "deletes free memory, so they pass");
    api.setHeapProbe(() -> 0.5);
    assertEquals(201, call("PUT", "/i/_doc/2", "{\"vector\": [0, 1]}").status());
  }

  @Test
  void explorerSearchesDoNotSpendTheExpensiveBudget() throws Exception {
    start(Limits.defaults().withRates(1, 100));
    assertEquals(200, call("POST", "/_viz/hnsw/build", "{\"n\": 50}").status());
    for (int i = 0; i < 5; i++) {
      assertEquals(200, call("POST", "/_viz/hnsw/search", "{\"x\": 0.5, \"y\": 0.5}").status());
    }
    assertEquals(429, call("POST", "/_viz/hnsw/build", "{\"n\": 50}").status());
  }

  @Test
  void expensiveOperationsAndAllRequestsAreRateLimitedPerClient() throws Exception {
    start(Limits.defaults().withRates(2, 8));
    String viz = "{\"n\": 50}";
    assertEquals(200, call("POST", "/_viz/hnsw/build", viz).status());
    assertEquals(200, call("POST", "/_viz/hnsw/build", viz).status());
    Resp third = call("POST", "/_viz/hnsw/build", viz);
    assertEquals(429, third.status());
    assertEquals("rate_limited_exception", third.body().at("/error/type").asText());
    assertTrue(Long.parseLong(third.raw().headers().firstValue("Retry-After").orElse("0")) >= 1);
    // 4 requests so far (PUT index + 3 viz); the general budget of 8 runs out after 4 more.
    int ok = 0;
    for (int i = 0; i < 6; i++) {
      if (call("GET", "/i/_count", null).status() == 200) {
        ok++;
      }
    }
    assertEquals(4, ok);
    assertEquals(200, call("GET", "/_health", null).status(), "liveness is never rate limited");
  }

  @Test
  void searchAndGraphParametersAreBounded() throws Exception {
    start(Limits.defaults());
    call("PUT", "/i/_doc/1", "{\"vector\": [1, 0]}");
    assertEquals(400, call("POST", "/i/_search", "{\"size\": 10001, \"query\": {\"match\": {\"text\": \"a\"}}}").status());
    assertEquals(400, call("POST", "/i/_search", "{\"knn\": {\"query_vector\": [1, 0], \"k\": 10001}}").status());
    assertEquals(400, call("POST", "/i/_search", "{\"knn\": {\"query_vector\": [1, 0], \"k\": 5, \"num_candidates\": 20000}}").status());
    Resp dims = call("POST", "/i/_search", "{\"knn\": {\"query_vector\": [1, 0, 0], \"k\": 1}}");
    assertEquals(400, dims.status());
    assertTrue(dims.body().at("/error/reason").asText().contains("dims"));
    assertEquals(400, call("PUT", "/g", "{\"dims\": 2, \"index\": {\"type\": \"hnsw\", \"m\": 256}}").status());
    assertEquals(400, call("PUT", "/g", "{\"dims\": 2, \"index\": {\"type\": \"hnsw\", \"ef_construction\": 5000}}").status());
    assertEquals(200, call("PUT", "/g", "{\"dims\": 2, \"index\": {\"type\": \"hnsw\", \"m\": 32, \"ef_construction\": 400}}").status());
  }

  @Test
  void demoProfileKeepsPublicBenchmarksSmall() throws Exception {
    start(Limits.demo().withRates(100, 0));
    JsonNode d = call("GET", "/_bench/_defaults", null).body();
    assertEquals(5_000, d.at("/limits/max_n").asInt());
    assertEquals(64, d.at("/limits/max_dims").asInt());
    Resp tooBig = call("POST", "/_bench", "{\"n\": 20000, \"dims\": 64}");
    assertEquals(400, tooBig.status(), String.valueOf(tooBig.body()));
    assertEquals(400, call("POST", "/_viz/hnsw/build", "{\"n\": 5000}").status());
    assertEquals(413, call("PUT", "/i/_doc/1", "{\"vector\": [1, 0], \"pad\": \"" + "x".repeat(20_000) + "\"}").status());
  }

  @Test
  void timedOutBenchmarkIsCancelledAndFreesTheRunner() throws Exception {
    engine = SearchEngine.inMemory();
    api = new HttpApi(engine, "127.0.0.1", 0, Security.open(), Limits.defaults());
    try (BenchmarkJobs jobs = new BenchmarkJobs(300)) {
      BenchmarkJobs.Job slow = jobs.submit(BenchmarkSpec.defaults(20_000, 64));
      long deadline = System.currentTimeMillis() + 30_000;
      while (slow.active() && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      assertEquals("timed_out", slow.status, slow.error);
      assertTrue(slow.finishedAt - slow.startedAt < 10_000, "cancelled promptly");
      // The single runner is free again: a new job is accepted and runs.
      BenchmarkJobs.Job next = jobs.submit(BenchmarkSpec.defaults(20_000, 64));
      assertTrue(next.active());
      next.cancel.set(true);
    }
  }

  @Test
  void rateLimiterTableIsBounded() {
    RateLimiter r = new RateLimiter(1);
    long now = 0;
    for (int i = 0; i < 20_000; i++) {
      r.acquire("10.0." + (i / 250) + "." + (i % 250), now);
    }
    assertTrue(r.clients() <= 10_001, "clients " + r.clients());
    assertTrue(r.acquire("fresh-client", now) > 0, "overflow clients share one exhausted bucket");
    assertEquals(0, r.acquire("fresh-client", now + 61_000_000_000L), "idle buckets are evicted");
  }
}
