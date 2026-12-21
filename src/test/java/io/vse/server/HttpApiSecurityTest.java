package io.vse.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Route-by-route authorization through the real HTTP server. */
class HttpApiSecurityTest {

  @TempDir
  Path dir;

  private SearchEngine engine;
  private HttpApi api;
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();

  static final String READER = ApiKeys.generate();
  static final String WRITER = ApiKeys.generate();
  static final String LOGS_WRITER = ApiKeys.generate();
  static final String ADMIN = ApiKeys.generate();

  record Resp(int status, JsonNode body, HttpResponse<String> raw) {}

  void start(Security security) throws Exception {
    engine = new SearchEngine(dir.resolve("data"), 1 << 20);
    api = new HttpApi(engine, "127.0.0.1", 0, security);
    api.start();
  }

  Security keys() throws Exception {
    Path file = dir.resolve("keys.json");
    Files.writeString(file, "{\"keys\":["
        + entry("reader", "reader", "*", READER) + ","
        + entry("writer", "writer", "*", WRITER) + ","
        + entry("logs", "writer", "logs-*", LOGS_WRITER) + ","
        + entry("admin", "admin", "*", ADMIN) + "]}");
    return Security.apiKeys(ApiKeys.load(file));
  }

  static String entry(String name, String role, String pattern, String key) {
    return "{\"name\":\"" + name + "\",\"role\":\"" + role + "\",\"indices\":[\"" + pattern
        + "\"],\"sha256\":\"" + ApiKeys.sha256Hex(key) + "\"}";
  }

  @AfterEach
  void stop() throws Exception {
    if (api != null) {
      api.close();
      engine.close();
    }
  }

  Resp call(String key, String method, String path, String body) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + path))
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body))
        .header("Content-Type", "application/json");
    if (key != null) {
      b.header("Authorization", "Bearer " + key);
    }
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    JsonNode n = null;
    if (!r.body().isEmpty() && r.body().startsWith("{") || r.body().startsWith("[")) {
      n = json.readTree(r.body());
    }
    return new Resp(r.statusCode(), n, r);
  }

  static final String DOC = "{\"vector\":[1,0,0],\"text\":\"hello\",\"tag\":\"a\"}";
  static final String SEARCH = "{\"knn\":{\"field\":\"vector\",\"query_vector\":[1,0,0],\"k\":1}}";

  @Test
  void rolesAndIndexPatternsAreEnforcedOnEveryRoute() throws Exception {
    List<String> logged = new ArrayList<>();
    Logger jul = Logger.getLogger(HttpApi.class.getName());
    Handler capture = new Handler() {
      @Override
      public void publish(LogRecord r) {
        logged.add(r.getMessage() + " " + r.getThrown());
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
    jul.addHandler(capture);
    try {
      start(keys());
      // Public routes.
      assertEquals(200, call(null, "GET", "/", null).status());
      assertEquals(200, call(null, "GET", "/_health", null).status());
      assertEquals(200, call(null, "GET", "/_ui/", null).status());

      // No or bad credentials: 401 with a Bearer challenge, before the index is even looked up.
      Resp anon = call(null, "POST", "/products/_search", SEARCH);
      assertEquals(401, anon.status());
      assertTrue(anon.raw().headers().firstValue("WWW-Authenticate").orElse("").startsWith("Bearer"));
      assertEquals(401, call(READER + "x", "GET", "/_cat/indices", null).status());
      assertEquals(401, call(null, "GET", "/_stats", null).status());

      // Index management needs admin.
      String settings = "{\"dims\":3}";
      assertEquals(403, call(WRITER, "PUT", "/products", settings).status());
      assertEquals(403, call(READER, "PUT", "/products", settings).status());
      assertEquals(200, call(ADMIN, "PUT", "/products", settings).status());
      assertEquals(200, call(ADMIN, "PUT", "/logs-app", settings).status());

      // Document writes need writer; reads need reader.
      assertEquals(403, call(READER, "PUT", "/products/_doc/1", DOC).status());
      assertEquals(201, call(WRITER, "PUT", "/products/_doc/1", DOC).status());
      assertEquals(200, call(READER, "GET", "/products/_doc/1", null).status());
      assertEquals(200, call(READER, "POST", "/products/_search", SEARCH).status());
      assertEquals(200, call(READER, "GET", "/products/_count", null).status());
      assertEquals(403, call(READER, "POST", "/products/_bulk",
          "{\"delete\":{\"_id\":\"1\"}}\n").status());
      assertEquals(403, call(READER, "DELETE", "/products/_doc/1", null).status());
      assertEquals(403, call(READER, "POST", "/products/_flush", null).status());
      assertEquals(200, call(WRITER, "POST", "/products/_flush", null).status());

      // Maintenance and benchmarks need admin.
      assertEquals(403, call(WRITER, "POST", "/products/_forcemerge", null).status());
      assertEquals(200, call(ADMIN, "POST", "/products/_forcemerge", null).status());
      assertEquals(403, call(WRITER, "GET", "/_bench/_defaults", null).status());
      assertEquals(403, call(WRITER, "POST", "/_viz/hnsw/build", "{}").status());
      assertEquals(200, call(ADMIN, "GET", "/_bench/_defaults", null).status());
      assertEquals(403, call(WRITER, "POST", "/_demo/products", "{\"n\":10}").status());
      assertEquals(403, call(WRITER, "DELETE", "/products", null).status());

      // Index patterns: the logs key may write logs-* only, and only sees logs-* in listings.
      assertEquals(201, call(LOGS_WRITER, "PUT", "/logs-app/_doc/1", DOC).status());
      assertEquals(403, call(LOGS_WRITER, "PUT", "/products/_doc/2", DOC).status());
      assertEquals(403, call(LOGS_WRITER, "POST", "/no-such-index/_search", SEARCH).status(),
          "existence of indices outside the pattern is not revealed");
      JsonNode cat = call(LOGS_WRITER, "GET", "/_cat/indices", null).body();
      assertEquals(1, cat.size());
      assertEquals("logs-app", cat.get(0).get("index").asText());
      JsonNode stats = call(LOGS_WRITER, "GET", "/_stats", null).body();
      assertFalse(stats.at("/indices").has("products"));
      assertEquals(2, call(ADMIN, "GET", "/_cat/indices", null).body().size());

      JsonNode me = call(LOGS_WRITER, "GET", "/_security/_authenticate", null).body();
      assertEquals("logs", me.get("username").asText());
      assertEquals("[\"logs-*\"]", me.get("indices").toString());

      assertEquals(200, call(ADMIN, "DELETE", "/products", null).status());
    } finally {
      jul.removeHandler(capture);
    }
    assertFalse(logged.isEmpty(), "denials are logged");
    for (String line : logged) {
      for (String key : List.of(READER, WRITER, LOGS_WRITER, ADMIN)) {
        assertFalse(line.contains(key), "a key leaked into the log: " + line);
        assertFalse(line.contains(ApiKeys.sha256Hex(key)), "a digest leaked into the log");
      }
    }
  }

  @Test
  void readOnlyModeServesSearchesAndBenchmarksButNoWrites() throws Exception {
    start(Security.open());
    assertEquals(200, call(null, "PUT", "/products", "{\"dims\":3}").status());
    assertEquals(201, call(null, "PUT", "/products/_doc/1", DOC).status());
    api.close();
    engine.close();
    engine = new SearchEngine(dir.resolve("data"), 1 << 20);
    api = new HttpApi(engine, "127.0.0.1", 0, Security.readOnly());
    api.start();

    assertEquals(200, call(null, "POST", "/products/_search", SEARCH).status());
    assertEquals(200, call(null, "GET", "/products/_doc/1", null).status());
    assertEquals(200, call(null, "GET", "/_bench/_defaults", null).status());
    for (String[] write : new String[][] {
        {"PUT", "/products/_doc/2", DOC}, {"DELETE", "/products/_doc/1", null},
        {"POST", "/products/_bulk", "{\"delete\":{\"_id\":\"1\"}}\n"},
        {"POST", "/products/_flush", null}, {"POST", "/products/_forcemerge", null},
        {"PUT", "/other", "{\"dims\":3}"}, {"DELETE", "/products", null},
        {"POST", "/_demo/products", "{\"n\":10}"}}) {
      Resp r = call(ADMIN, write[0], write[1], write[2]); // credentials do not unlock writes
      assertEquals(403, r.status(), write[0] + " " + write[1]);
      assertEquals("read_only_exception", r.body().at("/error/type").asText());
    }
    assertEquals(1, call(null, "GET", "/products/_count", null).body().get("count").asInt());
  }
}
