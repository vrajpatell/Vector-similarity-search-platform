package io.vse.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.vse.engine.BulkOp;
import io.vse.engine.Document;
import io.vse.engine.IndexSettings;
import io.vse.engine.SearchEngine;
import io.vse.engine.SearchIndex;
import io.vse.search.SearchRequest;
import io.vse.search.SearchResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Elasticsearch-compatible subset of the REST API, served by the JDK HTTP server with one
 * virtual thread per request (so blocking on fsync or locks never starves a platform pool).
 *
 * <pre>
 *   GET    /                         cluster info
 *   GET    /_health                  health
 *   GET    /_cat/indices             index list
 *   PUT    /{index}                  create index (settings body)
 *   GET    /{index}                  settings + stats
 *   DELETE /{index}                  delete index
 *   PUT    /{index}/_doc/{id}        index document
 *   POST   /{index}/_doc             index document with generated id
 *   GET    /{index}/_doc/{id}        get document
 *   DELETE /{index}/_doc/{id}        delete document
 *   POST   /{index}/_bulk            NDJSON bulk
 *   POST   /{index}/_search          knn / match / hybrid search
 *   POST   /{index}/_flush           snapshot + truncate WAL
 *   POST   /{index}/_forcemerge      expunge deletes, rebuild graph
 *   GET    /{index}/_stats           index statistics
 * </pre>
 */
public final class HttpApi implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(HttpApi.class.getName());
  static final long MAX_BODY_BYTES = 200L * 1024 * 1024;
  public static final String VERSION = "0.1.0";

  private final SearchEngine engine;
  /** snake_case for record properties (profile); map keys are written verbatim. */
  private final ObjectMapper json = new ObjectMapper()
      .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
  private final RequestParser parser = new RequestParser(json);
  private final HttpServer server;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

  public HttpApi(SearchEngine engine, String host, int port) throws IOException {
    this.engine = engine;
    this.server = HttpServer.create(new InetSocketAddress(host, port), 256);
    server.createContext("/", this::handle);
    server.setExecutor(executor);
  }

  public void start() {
    server.start();
  }

  public int port() {
    return server.getAddress().getPort();
  }

  @Override
  public void close() {
    server.stop(0);
    executor.shutdown();
  }

  private record Response(int status, Object body) {}

  private void handle(HttpExchange ex) throws IOException {
    long t0 = System.nanoTime();
    Response response;
    try {
      response = route(ex);
    } catch (SearchEngine.IndexNotFoundException e) {
      response = error(404, "index_not_found_exception", e.getMessage());
    } catch (SearchEngine.IndexAlreadyExistsException e) {
      response = error(400, "resource_already_exists_exception", e.getMessage());
    } catch (JsonProcessingException e) {
      response = error(400, "parse_exception", e.getOriginalMessage());
    } catch (IllegalArgumentException e) {
      response = error(400, "illegal_argument_exception", e.getMessage());
    } catch (BodyTooLargeException e) {
      response = error(413, "content_too_long_exception", e.getMessage());
    } catch (IllegalStateException e) {
      response = error(409, "illegal_state_exception", e.getMessage());
    } catch (Exception e) {
      LOG.log(System.Logger.Level.ERROR, "unhandled error for " + ex.getRequestURI(), e);
      response = error(500, "internal_server_error", String.valueOf(e));
    }
    byte[] bytes = response.body() == null ? new byte[0] : json.writeValueAsBytes(response.body());
    ex.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
    ex.getResponseHeaders().set("X-Took-Micros", Long.toString((System.nanoTime() - t0) / 1000));
    boolean head = "HEAD".equals(ex.getRequestMethod());
    ex.sendResponseHeaders(response.status(), head ? -1 : bytes.length);
    if (!head) {
      try (OutputStream out = ex.getResponseBody()) {
        out.write(bytes);
      }
    }
    ex.close();
  }

  private Response route(HttpExchange ex) throws IOException {
    String method = ex.getRequestMethod();
    String[] parts = Arrays.stream(ex.getRequestURI().getRawPath().split("/"))
        .filter(s -> !s.isEmpty())
        .map(s -> URLDecoder.decode(s, StandardCharsets.UTF_8))
        .toArray(String[]::new);

    if (parts.length == 0) {
      return ok(Map.of("name", "vse", "version", Map.of("number", VERSION),
          "tagline", "You Know, for Vectors"));
    }
    String first = parts[0];
    if (first.equals("_health") || (first.equals("_cluster") && parts.length > 1)) {
      return ok(Map.of("status", "green", "number_of_indices", engine.all().size()));
    }
    if (first.equals("_cat") && parts.length > 1 && parts[1].equals("indices")) {
      ArrayNode arr = json.createArrayNode();
      for (SearchIndex idx : engine.all()) {
        ObjectNode n = arr.addObject();
        n.put("index", idx.name());
        n.put("docs.count", idx.docCount());
        n.put("type", idx.settings().type().name().toLowerCase());
        n.put("dims", idx.settings().dims());
      }
      return ok(arr);
    }
    if (first.equals("_stats")) {
      ObjectNode n = json.createObjectNode();
      engine.snapshot().forEach((name, idx) -> n.set(name, json.valueToTree(idx.stats())));
      return ok(Map.of("indices", n));
    }
    if (first.startsWith("_")) {
      return error(400, "invalid_request", "unknown endpoint [/" + first + "]");
    }

    String index = first;
    if (parts.length == 1) {
      return switch (method) {
        case "PUT" -> {
          engine.create(index, IndexSettings.fromJson(body(ex)));
          yield ok(Map.of("acknowledged", true, "index", index));
        }
        case "GET" -> {
          SearchIndex idx = engine.get(index);
          ObjectNode n = json.createObjectNode();
          ObjectNode i = n.putObject(index);
          i.set("settings", idx.settings().toJson(json));
          i.set("stats", json.valueToTree(idx.stats()));
          yield ok(n);
        }
        case "HEAD" -> engine.exists(index) ? ok(null) : new Response(404, null);
        case "DELETE" -> {
          engine.delete(index);
          yield ok(Map.of("acknowledged", true));
        }
        default -> methodNotAllowed(method);
      };
    }

    String action = parts[1];
    SearchIndex idx = engine.get(index);
    return switch (action) {
      case "_doc" -> doc(ex, idx, method, parts.length > 2 ? parts[2] : null);
      case "_bulk" -> bulk(ex, idx);
      case "_search" -> search(ex, idx);
      case "_flush" -> {
        idx.flush();
        yield ok(Map.of("acknowledged", true));
      }
      case "_forcemerge" -> {
        idx.forceMerge();
        yield ok(Map.of("acknowledged", true, "docs", idx.docCount()));
      }
      case "_stats" -> ok(idx.stats());
      case "_count" -> ok(Map.of("count", idx.docCount()));
      default -> error(400, "invalid_request", "unknown action [" + action + "]");
    };
  }

  private Response doc(HttpExchange ex, SearchIndex idx, String method, String id)
      throws IOException {
    switch (method) {
      case "PUT", "POST" -> {
        String docId = id != null ? id : UUID.randomUUID().toString();
        boolean existed = id != null && idx.get(docId) != null;
        idx.index(parser.document(docId, body(ex)));
        return new Response(existed ? 200 : 201, Map.of("_index", idx.name(), "_id", docId,
            "result", existed ? "updated" : "created"));
      }
      case "GET" -> {
        requireId(id);
        Document d = idx.get(id);
        if (d == null) {
          return new Response(404, Map.of("_index", idx.name(), "_id", id, "found", false));
        }
        ObjectNode src = json.valueToTree(sourceWithVector(d));
        ObjectNode n = json.createObjectNode();
        n.put("_index", idx.name());
        n.put("_id", id);
        n.put("found", true);
        n.set("_source", src);
        return ok(n);
      }
      case "DELETE" -> {
        requireId(id);
        boolean deleted = idx.delete(id);
        return new Response(deleted ? 200 : 404, Map.of("_index", idx.name(), "_id", id,
            "result", deleted ? "deleted" : "not_found"));
      }
      default -> {
        return methodNotAllowed(method);
      }
    }
  }

  private static Map<String, Object> sourceWithVector(Document d) {
    Map<String, Object> m = new java.util.LinkedHashMap<>();
    if (d.vector() != null) {
      m.put("vector", d.vector());
    }
    if (d.text() != null) {
      m.put("text", d.text());
    }
    m.putAll(d.fields());
    return m;
  }

  private Response bulk(HttpExchange ex, SearchIndex idx) throws IOException {
    long t0 = System.nanoTime();
    List<BulkOp> ops = new ArrayList<>();
    List<String> actions = new ArrayList<>();
    byte[] raw = readBody(ex);
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(
        new ByteArrayInputStream(raw), StandardCharsets.UTF_8))) {
      String line;
      int lineNo = 0;
      while ((line = reader.readLine()) != null) {
        lineNo++;
        if (line.isBlank()) {
          continue;
        }
        JsonNode action = json.readTree(line);
        String type = action.fieldNames().hasNext() ? action.fieldNames().next() : "";
        JsonNode meta = action.path(type);
        String id = meta.hasNonNull("_id") ? meta.get("_id").asText() : UUID.randomUUID().toString();
        switch (type) {
          case "index", "create" -> {
            String src = reader.readLine();
            lineNo++;
            if (src == null) {
              throw new IllegalArgumentException("bulk line " + lineNo + ": missing source");
            }
            ops.add(new BulkOp.Index(parser.document(id, json.readTree(src))));
          }
          case "delete" -> ops.add(new BulkOp.Delete(id));
          default -> throw new IllegalArgumentException(
              "bulk line " + lineNo + ": unsupported action [" + type + "]");
        }
        actions.add(type);
      }
    }
    List<String> errors = idx.bulk(ops);
    ArrayNode items = json.createArrayNode();
    boolean anyError = false;
    for (int i = 0; i < ops.size(); i++) {
      ObjectNode item = items.addObject().putObject(actions.get(i));
      item.put("_index", idx.name());
      item.put("_id", ops.get(i).id());
      if (errors.get(i) == null) {
        item.put("status", actions.get(i).equals("delete") ? 200 : 201);
      } else {
        anyError = true;
        item.put("status", 400);
        item.putObject("error").put("type", "illegal_argument_exception")
            .put("reason", errors.get(i));
      }
    }
    ObjectNode resp = json.createObjectNode();
    resp.put("took", (System.nanoTime() - t0) / 1_000_000);
    resp.put("errors", anyError);
    resp.set("items", items);
    return ok(resp);
  }

  private Response search(HttpExchange ex, SearchIndex idx) throws IOException {
    JsonNode body = body(ex);
    SearchRequest req = parser.search(body);
    SearchResponse r = idx.search(req);
    ObjectNode resp = json.createObjectNode();
    resp.put("took", r.tookMicros() / 1000);
    resp.put("took_micros", r.tookMicros());
    resp.put("timed_out", false);
    ObjectNode hits = resp.putObject("hits");
    hits.putObject("total").put("value", r.hits().size()).put("relation", "eq");
    if (r.hits().isEmpty()) {
      hits.putNull("max_score");
    } else {
      hits.put("max_score", r.hits().get(0).score());
    }
    ArrayNode arr = hits.putArray("hits");
    for (SearchResponse.Hit h : r.hits()) {
      ObjectNode n = arr.addObject();
      n.put("_index", idx.name());
      n.put("_id", h.id());
      n.put("_score", h.score());
      if (h.source() != null) {
        n.set("_source", json.valueToTree(h.source()));
      }
    }
    if (body.path("profile").asBoolean(false)) {
      resp.set("profile", json.valueToTree(r.profile()));
    }
    return ok(resp);
  }

  private JsonNode body(HttpExchange ex) throws IOException {
    byte[] raw = readBody(ex);
    if (raw.length == 0) {
      return json.createObjectNode();
    }
    return json.readTree(raw);
  }

  private static byte[] readBody(HttpExchange ex) throws IOException {
    try (InputStream in = ex.getRequestBody()) {
      byte[] data = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, MAX_BODY_BYTES + 1));
      if (data.length > MAX_BODY_BYTES) {
        throw new BodyTooLargeException();
      }
      return data;
    }
  }

  private static void requireId(String id) {
    if (id == null) {
      throw new IllegalArgumentException("document id is required");
    }
  }

  private static Response ok(Object body) {
    return new Response(200, body);
  }

  private static Response methodNotAllowed(String method) {
    return error(405, "method_not_allowed", "method [" + method + "] not allowed");
  }

  private static Response error(int status, String type, String reason) {
    return new Response(status, Map.of("error", Map.of("type", type,
        "reason", reason == null ? "" : reason), "status", status));
  }

  static final class BodyTooLargeException extends RuntimeException {
    BodyTooLargeException() {
      super("request body exceeds " + MAX_BODY_BYTES + " bytes");
    }
  }
}
