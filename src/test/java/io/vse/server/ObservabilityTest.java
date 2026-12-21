package io.vse.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vse.engine.SearchEngine;
import io.vse.server.security.ApiKeys;
import io.vse.server.security.Security;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Request ids, structured logs, the access log, /_metrics and the health probes. */
class ObservabilityTest {

  @TempDir
  Path dir;

  private SearchEngine engine;
  private HttpApi api;
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();

  void start(Security security) throws Exception {
    engine = new SearchEngine(dir.resolve("data"), 1 << 20);
    api = new HttpApi(engine, "127.0.0.1", 0, security);
    api.start();
  }

  @AfterEach
  void stop() throws Exception {
    if (api != null) {
      api.close();
      engine.close();
    }
  }

  HttpResponse<String> call(String method, String path, String body, String... headers)
      throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + path))
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body))
        .header("Content-Type", "application/json");
    for (int i = 0; i + 1 < headers.length; i += 2) {
      b.header(headers[i], headers[i + 1]);
    }
    return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** The value of a sample such as {@code name{labels} 12}. */
  static double sample(String metrics, String nameAndLabels) {
    Matcher m = Pattern.compile("^" + Pattern.quote(nameAndLabels) + " (\\S+)$", Pattern.MULTILINE)
        .matcher(metrics);
    assertTrue(m.find(), "no sample " + nameAndLabels + " in\n" + metrics);
    return Double.parseDouble(m.group(1));
  }

  @Test
  void everyResponseCarriesARequestIdAndUnsafeIdsAreReplaced() throws Exception {
    start(Security.open());
    String given = call("GET", "/_health", null, "X-Request-Id", "trace-42.a:b")
        .headers().firstValue("X-Request-Id").orElseThrow();
    assertEquals("trace-42.a:b", given);

    String generated = call("GET", "/_health", null).headers().firstValue("X-Request-Id")
        .orElseThrow();
    assertTrue(generated.matches("[0-9a-f]{16}"), generated);

    for (String unsafe : new String[] {"has space", "x".repeat(129), "a\"b", "é"}) {
      String id = call("GET", "/_health", null, "X-Request-Id", unsafe).headers()
          .firstValue("X-Request-Id").orElseThrow();
      assertNotEquals(unsafe, id);
      assertTrue(id.matches("[0-9a-f]{16}"), id);
    }
    // Errors carry the id too, so a client can quote it.
    assertTrue(call("GET", "/missing/_doc/1", null, "X-Request-Id", "r1").headers()
        .firstValue("X-Request-Id").orElseThrow().equals("r1"));
  }

  @Test
  void jsonLogLinesAreStructuredAndCarryTheRequestId() throws Exception {
    Logging.JsonFormatter f = new Logging.JsonFormatter();
    LogRecord r = new LogRecord(Level.WARNING, "flushed index [{0}] in {1} ms");
    r.setLoggerName("io.vse.engine.SearchIndex");
    r.setParameters(new Object[] {"a\"b", 12});
    Logging.setRequestId("req-1");
    try {
      JsonNode n = json.readTree(f.format(r));
      assertEquals("WARN", n.path("level").asText());
      assertEquals("flushed index [a\"b] in 12 ms", n.path("message").asText());
      assertEquals("req-1", n.path("request_id").asText());
      assertEquals("io.vse.engine.SearchIndex", n.path("logger").asText());
      assertTrue(n.path("ts").asText().endsWith("Z"));
    } finally {
      Logging.setRequestId(null);
    }
    LogRecord e = new LogRecord(Level.SEVERE, "request {0}");
    e.setParameters(new Object[] {Map.of("status", 500)});
    e.setThrown(new IllegalStateException("boom\nsecond line"));
    String line = f.format(e);
    assertEquals(1, line.strip().lines().count(), "one line per record, even with a stack");
    JsonNode n = json.readTree(line);
    assertEquals("ERROR", n.path("level").asText());
    assertEquals(500, n.at("/fields/status").asInt());
    assertTrue(n.path("stack").asText().contains("IllegalStateException"));
    assertFalse(n.has("request_id"));
  }

  @Test
  void accessLogHasRouteStatusAndTimingButNoQueryOrCredentials() throws Exception {
    Path keys = dir.resolve("keys.json");
    String reader = ApiKeys.generate();
    Files.writeString(keys, "{\"keys\":[" + HttpApiSecurityTest.entry("reader", "reader", "*",
        reader) + "]}");
    start(Security.apiKeys(ApiKeys.load(keys)));
    api.accessLog(true);
    List<LogRecord> records = new ArrayList<>();
    Handler capture = new Handler() {
      @Override
      public void publish(LogRecord record) {
        records.add(record);
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
    Logger access = Logger.getLogger(Logging.ACCESS_LOGGER);
    access.addHandler(capture);
    try {
      call("GET", "/_stats?token=secret-in-query", null, "Authorization", "Bearer " + reader,
          "X-Request-Id", "acc-1");
      call("GET", "/_stats", null, "Authorization", "Bearer wrong");
    } finally {
      access.removeHandler(capture);
    }
    assertEquals(2, records.size());
    Formatted first = new Formatted(new Logging.JsonFormatter().format(records.get(0)));
    assertEquals("/_stats", first.fields().path("path").asText());
    assertEquals(200, first.fields().path("status").asInt());
    assertEquals("observability", first.fields().path("route").asText());
    assertTrue(first.fields().path("took_ms").asDouble() >= 0);
    assertEquals(401, new Formatted(new Logging.JsonFormatter().format(records.get(1))).fields()
        .path("status").asInt());
    for (LogRecord rec : records) {
      String all = new Logging.JsonFormatter().format(rec);
      assertFalse(all.contains("secret-in-query"), all);
      assertFalse(all.contains(reader), all);
      assertFalse(all.contains("wrong"), all);
    }
  }

  private record Formatted(JsonNode node) {
    Formatted(String line) throws Exception {
      this(new ObjectMapper().readTree(line));
    }

    JsonNode fields() {
      return node.path("fields");
    }
  }

  @Test
  void metricsCoverRequestsLatencyJvmWalAndSnapshots() throws Exception {
    start(Security.open());
    assertEquals(200, call("PUT", "/m", "{\"dims\": 2}").statusCode());
    assertEquals(201, call("PUT", "/m/_doc/1", "{\"vector\": [1, 0], \"tag\": \"a\"}").statusCode());
    for (int i = 0; i < 3; i++) {
      assertEquals(200, call("POST", "/m/_search",
          "{\"knn\": {\"query_vector\": [1, 0], \"k\": 1}}").statusCode());
    }
    assertEquals(404, call("GET", "/nope/_doc/1", null).statusCode());

    String before = call("GET", "/_metrics", null).body();
    assertEquals(0, sample(before, "vse_snapshot_total{index=\"m\"}"));
    assertTrue(sample(before, "vse_wal_size_bytes{index=\"m\"}") > 0);
    assertEquals(200, call("POST", "/m/_flush", null).statusCode());

    HttpResponse<String> r = call("GET", "/_metrics", null);
    assertEquals(200, r.statusCode());
    assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"));
    String m = r.body();
    assertTrue(m.contains("vse_build_info{version=\"" + io.vse.Version.CURRENT + "\"} 1"));
    assertEquals(3, sample(m, "vse_http_requests_total{route=\"search\",status=\"2xx\"}"));
    assertEquals(1, sample(m, "vse_http_requests_total{route=\"doc_read\",status=\"4xx\"}"));
    assertEquals(3, sample(m, "vse_http_request_duration_seconds_count{route=\"search\"}"));
    assertEquals(3, sample(m, "vse_http_request_duration_seconds_bucket{route=\"search\",le=\"+Inf\"}"));
    // Buckets are cumulative.
    double previous = 0;
    Matcher b = Pattern.compile("^vse_http_request_duration_seconds_bucket\\{route=\"search\","
        + "le=\"[^\"]+\"} (\\S+)$", Pattern.MULTILINE).matcher(m);
    while (b.find()) {
      double v = Double.parseDouble(b.group(1));
      assertTrue(v >= previous);
      previous = v;
    }
    assertEquals(1, sample(m, "vse_index_docs{index=\"m\"}"));
    assertEquals(3, sample(m, "vse_index_operations_search_total{index=\"m\"}"));
    assertEquals(1, sample(m, "vse_snapshot_total{index=\"m\"}"));
    assertEquals(0, sample(m, "vse_snapshot_failures_total{index=\"m\"}"));
    assertEquals(0, sample(m, "vse_wal_size_bytes{index=\"m\"}"), "the flush truncates the WAL");
    assertTrue(sample(m, "vse_snapshot_size_bytes{index=\"m\"}") > 0);
    assertTrue(sample(m, "vse_snapshot_last_success_timestamp_seconds{index=\"m\"}") > 1.6e9);
    assertTrue(sample(m, "vse_jvm_heap_used_bytes") > 0);
    assertTrue(m.contains("vse_jvm_gc_collections_total{gc=\""));
    assertTrue(sample(m, "vse_disk_free_bytes") > 0);
    assertEquals(0, sample(m, "vse_disk_writes_blocked"));
    assertEquals(1, sample(m, "vse_ready"));
    // Every non-comment line is "name{labels} value" or "name value".
    for (String line : m.split("\n")) {
      if (!line.startsWith("#")) {
        assertTrue(line.matches("[a-z_]+(\\{[^}]*})? -?[0-9.E+-]+|[a-z_]+\\{[^}]*} \\+?Inf"),
            line);
      }
    }
  }

  @Test
  void metricsNeedReadAccessAndShowOnlyVisibleIndices() throws Exception {
    Path keys = dir.resolve("keys.json");
    String logs = ApiKeys.generate();
    String admin = ApiKeys.generate();
    Files.writeString(keys, "{\"keys\":[" + HttpApiSecurityTest.entry("logs", "reader",
        "logs-*", logs) + "," + HttpApiSecurityTest.entry("admin", "admin", "*", admin) + "]}");
    start(Security.apiKeys(ApiKeys.load(keys)));
    call("PUT", "/logs-a", "{\"dims\": 2}", "Authorization", "Bearer " + admin);
    call("PUT", "/secret", "{\"dims\": 2}", "Authorization", "Bearer " + admin);
    assertEquals(401, call("GET", "/_metrics", null).statusCode());
    String m = call("GET", "/_metrics", null, "Authorization", "Bearer " + logs).body();
    assertTrue(m.contains("index=\"logs-a\""));
    assertFalse(m.contains("secret"), "an index the key cannot read must not appear");
  }

  @Test
  void livenessAndReadinessProbes() throws Exception {
    start(Security.readOnly());
    // Public, like /_health: a probe has no key.
    assertEquals(200, call("GET", "/_health/live", null).statusCode());
    HttpResponse<String> ready = call("GET", "/_health/ready", null);
    assertEquals(200, ready.statusCode());
    assertEquals("ready", json.readTree(ready.body()).path("status").asText());

    // A failed index makes the node unready (it still answers liveness).
    stop();
    api = null;
    Path data = dir.resolve("data");
    Path broken = data.resolve("indices").resolve("broken");
    Files.createDirectories(broken);
    Files.writeString(broken.resolve("settings.json"), "{not json");
    start(Security.open());
    assertEquals(200, call("GET", "/_health/live", null).statusCode());
    HttpResponse<String> unready = call("GET", "/_health/ready", null);
    assertEquals(503, unready.statusCode());
    assertEquals(1, json.readTree(unready.body()).path("unavailable_indices").asInt());
    assertEquals(0, sample(call("GET", "/_metrics", null).body(), "vse_ready"));
  }

  @Test
  void drainingTurnsReadinessOffButKeepsServing() throws Exception {
    start(Security.open());
    assertEquals(200, call("GET", "/_health/ready", null).statusCode());
    api.beginDrain();
    HttpResponse<String> r = call("GET", "/_health/ready", null);
    assertEquals(503, r.statusCode());
    assertTrue(json.readTree(r.body()).path("draining").asBoolean());
    assertEquals(200, call("GET", "/_health/live", null).statusCode());
    assertEquals(200, call("GET", "/_cat/indices", null).statusCode(), "in-flight work continues");
  }
}
