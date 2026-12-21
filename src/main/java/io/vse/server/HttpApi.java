package io.vse.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.vse.bench.BenchmarkSpec;
import io.vse.engine.BulkOp;
import io.vse.engine.Document;
import io.vse.engine.IndexSettings;
import io.vse.engine.SearchEngine;
import io.vse.engine.SearchIndex;
import io.vse.search.SearchRequest;
import io.vse.search.SearchResponse;
import io.vse.server.security.Permission;
import io.vse.server.security.Principal;
import io.vse.server.security.Security;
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
 *   GET    /_health/live             liveness (always 200 while the process serves)
 *   GET    /_health/ready            readiness (503 while draining or an index is unavailable)
 *   GET    /_metrics                 Prometheus text, filtered to the indices the key can read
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
 *
 *   GET    /_ui/                     web console (search playground, benchmark testing ground,
 *                                    HNSW explorer)
 *   POST   /_bench                   start a benchmark job (BenchmarkSpec JSON)
 *   GET    /_bench, /_bench/{id}     list jobs / job progress and rows
 *   DELETE /_bench/{id}              cancel a job
 *   GET    /_bench/_defaults         default spec and server limits
 *   POST   /_viz/hnsw/build          build a 2-D graph for the explorer
 *   POST   /_viz/hnsw/search         traced search on that graph
 *   POST   /_demo/products           load a synthetic product catalogue
 *
 *   GET    /_backup                  list backups
 *   PUT    /_backup/{name}           verified backup of the given (or all managed) indices
 *   GET    /_backup/{name}           verify a backup's checksums
 *   POST   /_backup/{name}/_restore  restore one index under a new name (never overwrites)
 *
 *   Permissions per route, and the full DSL: docs/API.md.
 * </pre>
 */
public final class HttpApi implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(HttpApi.class.getName());

  static {
    // The JDK server leaves Nagle's algorithm on, so a response written in two segments waits
    // for the client's delayed ACK: about 40 ms on every keep-alive request (measured: search p50
    // 44 ms over HTTP against 0.08 ms in process). The property is read once, when the first
    // server is created; an explicit -Dsun.net.httpserver.nodelay=false still wins.
    if (System.getProperty("sun.net.httpserver.nodelay") == null) {
      System.setProperty("sun.net.httpserver.nodelay", "true");
    }
  }
  public static final String VERSION = io.vse.Version.CURRENT;

  private final SearchEngine engine;
  /** snake_case for record properties (profile); map keys are written verbatim. */
  private final ObjectMapper json = new ObjectMapper()
      .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
  private final RequestParser parser = new RequestParser(json);
  private final HttpServer server;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final BenchmarkJobs benchmarks;
  private final HnswExplorer explorer = new HnswExplorer();
  private final Security security;
  private final Limits limits;
  private final java.util.concurrent.Semaphore searchSlots;
  private final java.util.concurrent.Semaphore writeSlots;
  private final java.util.concurrent.Semaphore maintenanceSlot = new java.util.concurrent.Semaphore(1);
  private final RateLimiter requestRate;
  private final RateLimiter expensiveRate;
  private final MemoryGuard memory;
  private volatile boolean trustForwardedFor;
  private final Metrics metrics = new Metrics();
  private volatile boolean draining;
  private volatile boolean accessLog;
  private static final System.Logger ACCESS = System.getLogger(Logging.ACCESS_LOGGER);

  /** An unauthenticated API: for tests, embedding and loopback-only servers. */
  public HttpApi(SearchEngine engine, String host, int port) throws IOException {
    this(engine, host, port, Security.open());
  }

  public HttpApi(SearchEngine engine, String host, int port, Security security)
      throws IOException {
    this(engine, host, port, security, Limits.defaults());
  }

  public HttpApi(SearchEngine engine, String host, int port, Security security, Limits limits)
      throws IOException {
    this.engine = engine;
    this.security = security;
    this.limits = limits;
    this.searchSlots = new java.util.concurrent.Semaphore(limits.maxConcurrentSearches());
    this.writeSlots = new java.util.concurrent.Semaphore(limits.maxConcurrentWrites());
    this.requestRate = new RateLimiter(limits.requestsPerMinute());
    this.expensiveRate = new RateLimiter(limits.expensivePerMinute());
    this.memory = new MemoryGuard(limits.heapLimit());
    this.benchmarks = new BenchmarkJobs(limits.benchTimeoutMillis());
    explorer.setMaxPoints(limits.explorerMaxPoints());
    this.server = HttpServer.create(new InetSocketAddress(host, port), 256);
    server.createContext("/", this::handle);
    server.setExecutor(executor);
  }

  /**
   * Identify clients by the first {@code X-Forwarded-For} address for rate limiting. Only enable
   * behind a proxy that sets the header itself; otherwise clients could pick their own key.
   */
  public void trustForwardedFor(boolean trust) {
    this.trustForwardedFor = trust;
  }

  /** Test hook: the search slots, so a test can occupy them. */
  java.util.concurrent.Semaphore searchSlots() {
    return searchSlots;
  }

  /** Test hook for the heap circuit breaker. */
  void setHeapProbe(java.util.function.DoubleSupplier probe) {
    memory.setProbe(probe);
  }

  /** Writes one log line per request to {@link Logging#ACCESS_LOGGER}. Off by default. */
  public void accessLog(boolean on) {
    this.accessLog = on;
  }

  public void start() {
    server.start();
  }

  /** Readiness turns 503 from now on; requests are still served. */
  void beginDrain() {
    draining = true;
  }

  /**
   * Stops accepting new work: readiness turns 503 so a load balancer drains this node, requests
   * in flight finish (up to {@code graceSeconds}), then the server stops.
   */
  public void close(int graceSeconds) {
    beginDrain();
    server.stop(Math.max(0, graceSeconds));
    executor.shutdown();
    benchmarks.close();
  }

  public int port() {
    return server.getAddress().getPort();
  }

  @Override
  public void close() {
    draining = true;
    server.stop(0);
    executor.shutdown();
    benchmarks.close();
  }

  private record Response(int status, Object body) {}

  /** A non-JSON body (static UI files). */
  private record Raw(byte[] bytes, String contentType) {}

  private record Redirect(String location) {}

  private static final java.util.regex.Pattern ASSET = java.util.regex.Pattern.compile(
      "[a-zA-Z0-9_-]+\\.(html|js|css|svg|ico)");

  private void handle(HttpExchange ex) throws IOException {
    long t0 = System.nanoTime();
    String requestId = Logging.requestId(ex.getRequestHeaders().getFirst("X-Request-Id"));
    Logging.setRequestId(requestId);
    ex.getResponseHeaders().set("X-Request-Id", requestId);
    Response response = null;
    try {
      response = respond(ex, requestId, t0);
    } finally {
      long took = System.nanoTime() - t0;
      int status = response == null ? 500 : response.status();
      String path = ex.getRequestURI().getRawPath();
      Metrics.Route route = Metrics.classify(ex.getRequestMethod(), pathParts(path));
      metrics.record(route, status, errorType(response), took);
      if (accessLog) {
        // The path only: query strings and headers are never logged.
        Map<String, Object> f = new java.util.LinkedHashMap<>();
        f.put("method", ex.getRequestMethod());
        f.put("path", path);
        f.put("route", route.label());
        f.put("status", status);
        f.put("took_ms", Math.round(took / 1e4) / 100.0);
        ACCESS.log(System.Logger.Level.INFO, "request {0}", f);
      }
      Logging.setRequestId(null);
    }
  }

  private static String errorType(Response r) {
    if (r != null && r.body() instanceof Map<?, ?> m && m.get("error") instanceof Map<?, ?> e
        && e.get("type") instanceof String t) {
      return t;
    }
    return null;
  }

  private static String[] pathParts(String rawPath) {
    return Arrays.stream(rawPath.split("/")).filter(p -> !p.isEmpty()).toArray(String[]::new);
  }

  private Response respond(HttpExchange ex, String requestId, long t0) throws IOException {
    Response response;
    try {
      response = route(ex);
    } catch (Rejected e) {
      if (e.retryAfterSeconds > 0) {
        ex.getResponseHeaders().set("Retry-After", Long.toString(e.retryAfterSeconds));
      }
      response = error(e.status, e.type, e.getMessage());
    } catch (Security.Denied e) {
      if (e.status == 401) {
        ex.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"vse\"");
      }
      // Never log the Authorization header: only the route and the reason.
      LOG.log(System.Logger.Level.INFO, "denied " + ex.getRequestMethod() + " "
          + ex.getRequestURI().getRawPath() + ": " + e.getMessage());
      response = error(e.status, e.type, e.getMessage());
    } catch (SearchIndex.WritesBlockedException e) {
      response = error(507, "insufficient_storage_exception", e.getMessage());
    } catch (SearchEngine.IndexUnavailableException e) {
      response = error(503, "index_unavailable_exception", e.getMessage());
    } catch (SearchEngine.IndexNotFoundException e) {
      response = error(404, "index_not_found_exception", e.getMessage());
    } catch (SearchEngine.IndexAlreadyExistsException e) {
      response = error(400, "resource_already_exists_exception", e.getMessage());
    } catch (io.vse.engine.Backups.InvalidBackupException e) {
      response = error(422, "invalid_backup_exception", e.getMessage());
    } catch (JsonProcessingException e) {
      response = error(400, "parse_exception", e.getOriginalMessage());
    } catch (IllegalArgumentException e) {
      response = error(400, "illegal_argument_exception", e.getMessage());
    } catch (BodyTooLargeException e) {
      response = error(413, "content_too_long_exception", e.getMessage());
    } catch (IllegalStateException e) {
      response = error(409, "illegal_state_exception", e.getMessage());
    } catch (Exception e) {
      LOG.log(System.Logger.Level.ERROR, "unhandled error for " + ex.getRequestMethod() + " "
          + ex.getRequestURI().getRawPath() + " (request " + requestId + ")", e);
      // Details stay in the server log; the client gets the id to find them.
      response = error(500, "internal_server_error", "internal error; request_id " + requestId);
    }
    byte[] bytes;
    if (response.body() instanceof Raw raw) {
      bytes = raw.bytes();
      ex.getResponseHeaders().set("Content-Type", raw.contentType());
      ex.getResponseHeaders().set("Cache-Control", "no-cache");
    } else if (response.body() instanceof Redirect r) {
      bytes = new byte[0];
      ex.getResponseHeaders().set("Location", r.location());
    } else {
      bytes = response.body() == null ? new byte[0] : json.writeValueAsBytes(response.body());
      ex.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
    }
    ex.getResponseHeaders().set("X-Took-Micros", Long.toString((System.nanoTime() - t0) / 1000));
    boolean head = "HEAD".equals(ex.getRequestMethod());
    ex.sendResponseHeaders(response.status(), head ? -1 : bytes.length);
    if (!head) {
      try (OutputStream out = ex.getResponseBody()) {
        out.write(bytes);
      }
    }
    ex.close();
    return response;
  }

  private Response route(HttpExchange ex) throws IOException {
    String method = ex.getRequestMethod();
    String[] parts = Arrays.stream(ex.getRequestURI().getRawPath().split("/"))
        .filter(s -> !s.isEmpty())
        .map(s -> URLDecoder.decode(s, StandardCharsets.UTF_8))
        .toArray(String[]::new);

    if (parts.length == 0) {
      String accept = ex.getRequestHeaders().getFirst("Accept");
      if (method.equals("GET") && accept != null && accept.contains("text/html")) {
        return new Response(302, new Redirect("/_ui/")); // browsers get the console
      }
      return ok(Map.of("name", "vse", "version", Map.of("number", VERSION),
          "tagline", "You Know, for Vectors"));
    }
    String first = parts[0];
    if (first.equals("_health") && parts.length == 2 && parts[1].equals("live")) {
      // Liveness: the process is serving HTTP. Restart only if this stops answering.
      return ok(Map.of("status", "live"));
    }
    if (first.equals("_health") && parts.length == 2 && parts[1].equals("ready")) {
      // Readiness: send traffic here. Not while draining or while an index failed to open.
      int failedCount = engine.failedIndices().size();
      boolean blocked = Boolean.TRUE.equals(engine.diskStats().get("writes_blocked"));
      boolean ready = !draining && failedCount == 0;
      Map<String, Object> body = new java.util.LinkedHashMap<>();
      body.put("status", ready ? "ready" : "not_ready");
      body.put("draining", draining);
      body.put("unavailable_indices", failedCount);
      body.put("writes_blocked", blocked);
      return new Response(ready ? 200 : 503, body);
    }
    // Public: liveness and the console's static files (the console sends the API key itself).
    if (first.equals("_health") || (first.equals("_cluster") && parts.length > 1)) {
      // Public, so counts only: index names and paths are in the authenticated /_stats.
      int failedCount = engine.failedIndices().size();
      boolean blocked = Boolean.TRUE.equals(engine.diskStats().get("writes_blocked"));
      String status = failedCount > 0 ? "red" : blocked ? "yellow" : "green";
      return new Response(failedCount > 0 ? 503 : 200, Map.of("status", status,
          "number_of_indices", engine.all().size(), "unavailable_indices", failedCount,
          "writes_blocked", blocked));
    }
    if (first.equals("_ui")) {
      if (parts.length == 1 && !ex.getRequestURI().getRawPath().endsWith("/")) {
        return new Response(302, new Redirect("/_ui/"));
      }
      return asset(parts.length == 1 ? "index.html" : parts[1]);
    }
    Principal who = security.authenticate(ex.getRequestHeaders().getFirst("Authorization"));
    String client = clientKey(ex);
    rateLimit(requestRate, client, "requests");
    if (first.equals("_security") && parts.length == 2 && parts[1].equals("_authenticate")) {
      security.authorize(who, Permission.READ, null);
      return ok(Map.of("username", who.name(), "mode", security.mode().name().toLowerCase(),
          "permissions", who.permissions().stream().map(p -> p.name().toLowerCase()).toList(),
          "indices", who.indices()));
    }
    if (first.equals("_bench")) {
      security.authorize(who, Permission.BENCH, null);
      if (method.equals("POST") && parts.length == 1) {
        rateLimit(expensiveRate, client, "expensive operations");
        checkMemory();
      }
      return bench(ex, method, parts);
    }
    if (first.equals("_viz") && parts.length == 3 && parts[1].equals("hnsw") && method.equals("POST")) {
      security.authorize(who, Permission.BENCH, null);
      if (parts[2].equals("build")) {
        // Building the graph is the expensive part; a search over at most explorerMaxPoints 2-d
        // points is cheap and only counts against the general request budget.
        rateLimit(expensiveRate, client, "expensive operations");
      }
      return switch (parts[2]) {
        case "build" -> ok(explorer.build(body(ex)));
        case "search" -> ok(explorer.search(body(ex)));
        default -> error(400, "invalid_request", "unknown explorer action [" + parts[2] + "]");
      };
    }
    if (first.equals("_demo") && parts.length == 2 && parts[1].equals("products") && method.equals("POST")) {
      security.authorize(who, Permission.MANAGE, null); // refuse before reading the body
      rateLimit(expensiveRate, client, "expensive operations");
      checkMemory();
      JsonNode b = body(ex);
      String target = b.path("index").asText("demo-products");
      security.authorize(who, Permission.MANAGE, target);
      return ok(DemoData.load(engine, target, b.path("n").asInt(5_000), b.path("dims").asInt(64),
          b.path("type").asText("hnsw"), b.path("replace").asBoolean(false)));
    }
    if (first.equals("_backup")) {
      if (!method.equals("GET")) {
        security.authorize(who, Permission.MANAGE, null);
        rateLimit(expensiveRate, client, "expensive operations");
        checkMemory();
      }
      return backup(ex, who, method, parts);
    }
    if (first.equals("_cat") && parts.length > 1 && parts[1].equals("indices")) {
      security.authorize(who, Permission.READ, null);
      ArrayNode arr = json.createArrayNode();
      for (SearchIndex idx : engine.all()) {
        if (!security.visible(who, idx.name())) {
          continue;
        }
        ObjectNode n = arr.addObject();
        n.put("index", idx.name());
        n.put("docs.count", idx.docCount());
        n.put("type", idx.settings().type().name().toLowerCase());
        n.put("dims", idx.settings().dims());
      }
      return ok(arr);
    }
    if (first.equals("_metrics") && parts.length == 1 && method.equals("GET")) {
      security.authorize(who, Permission.READ, null);
      List<SearchIndex> visible = engine.snapshot().entrySet().stream()
          .filter(e -> security.visible(who, e.getKey())).map(Map.Entry::getValue).toList();
      String text = metrics.render(visible, engine.diskStats(), engine.failedIndices().size(),
          draining);
      return new Response(200, new Raw(text.getBytes(StandardCharsets.UTF_8),
          "text/plain; version=0.0.4; charset=utf-8"));
    }
    if (first.equals("_stats")) {
      security.authorize(who, Permission.READ, null);
      ObjectNode n = json.createObjectNode();
      long vectorBytes = 0;
      long metadataBytes = 0;
      for (var e : engine.snapshot().entrySet()) {
        if (!security.visible(who, e.getKey())) {
          continue;
        }
        Map<String, Object> st = e.getValue().stats();
        vectorBytes += ((Number) ((Map<?, ?>) st.get("vectors")).get("hot_bytes")).longValue();
        metadataBytes += ((Number) ((Map<?, ?>) st.get("metadata")).get("estimated_bytes"))
            .longValue();
        n.set(e.getKey(), json.valueToTree(st));
      }
      var heap = java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
      Map<String, Object> memory = new java.util.LinkedHashMap<>();
      memory.put("heap_used_bytes", heap.getUsed());
      memory.put("heap_committed_bytes", heap.getCommitted());
      memory.put("heap_max_bytes", heap.getMax());
      memory.put("vectors_hot_bytes", vectorBytes);
      memory.put("metadata_estimated_bytes", metadataBytes);
      Map<String, Object> node = new java.util.LinkedHashMap<>();
      node.put("memory", memory);
      node.put("disk", engine.diskStats());
      Map<String, String> failedIdx = new java.util.TreeMap<>();
      engine.failedIndices().forEach((name, why) -> {
        if (security.visible(who, name)) {
          failedIdx.put(name, why);
        }
      });
      node.put("unavailable_indices", failedIdx);
      return ok(Map.of("indices", n, "node", node));
    }
    if (first.startsWith("_")) {
      return error(400, "invalid_request", "unknown endpoint [/" + first + "]");
    }

    String index = first;
    if (parts.length == 1) {
      security.authorize(who, method.equals("PUT") || method.equals("DELETE")
          ? Permission.MANAGE : Permission.READ, index);
      return switch (method) {
        case "PUT" -> {
          checkMemory();
          engine.create(index, checkIndexSettings(IndexSettings.fromJson(body(ex))));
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
    // Authorize before looking the index up, so a caller cannot probe which indices exist.
    Permission needed = permission(action, method);
    security.authorize(who, needed, index);
    SearchIndex idx = engine.get(index);
    return switch (action) {
      case "_doc" -> {
        if (needed == Permission.WRITE) {
          if (!method.equals("DELETE")) {
            checkMemory();
          }
          yield withSlot(writeSlots, "write", () -> doc(ex, idx, method, parts.length > 2 ? parts[2] : null));
        }
        yield doc(ex, idx, method, parts.length > 2 ? parts[2] : null);
      }
      case "_bulk" -> {
        checkMemory();
        yield withSlot(writeSlots, "write", () -> bulk(ex, idx));
      }
      case "_search" -> withSlot(searchSlots, "search", () -> search(ex, idx));
      case "_flush" -> withSlot(writeSlots, "write", () -> {
        idx.flush();
        return ok(Map.of("acknowledged", true));
      });
      case "_forcemerge" -> {
        rateLimit(expensiveRate, client, "expensive operations");
        if (!maintenanceSlot.tryAcquire()) {
          throw new Rejected(429, "es_rejected_execution_exception",
              "a force merge is already running; retry when it finishes", 5);
        }
        try {
          idx.forceMerge();
        } finally {
          maintenanceSlot.release();
        }
        yield ok(Map.of("acknowledged", true, "docs", idx.docCount()));
      }
      case "_stats" -> ok(idx.stats());
      case "_count" -> ok(Map.of("count", idx.docCount()));
      default -> error(400, "invalid_request", "unknown action [" + action + "]");
    };
  }

  /**
   * <pre>
   *   GET  /_backup                    list backups
   *   PUT  /_backup/{name}             back up {"indices": [...]} (default: every index you may manage)
   *   GET  /_backup/{name}             verify checksums and return the manifest
   *   POST /_backup/{name}/_restore    {"index": "src", "as": "new-name"}: restore as a new index
   * </pre>
   * All need the manage permission (and, for indices, access to each one).
   */
  private Response backup(HttpExchange ex, Principal who, String method, String[] parts)
      throws IOException {
    security.authorize(who, Permission.MANAGE, null);
    java.nio.file.Path root = engine.backupDir();
    if (root == null) {
      return error(400, "repository_missing_exception",
          "backups are disabled: start the server with --backup-dir (VSE_BACKUP_DIR)");
    }
    if (parts.length == 1 && method.equals("GET")) {
      return ok(Map.of("backups", io.vse.engine.Backups.list(root)));
    }
    if (parts.length < 2) {
      return methodNotAllowed(method);
    }
    String name = parts[1];
    if (parts.length == 2 && method.equals("PUT")) {
      JsonNode b = body(ex);
      List<String> names = new ArrayList<>();
      if (b.has("indices")) {
        b.get("indices").forEach(n -> names.add(n.asText()));
      } else {
        for (SearchIndex idx : engine.all()) {
          if (who.mayAccess(idx.name()) && !SearchEngine.isStaging(idx.name())) {
            names.add(idx.name());
          }
        }
      }
      for (String n : names) {
        security.authorize(who, Permission.MANAGE, n);
      }
      return ok(io.vse.engine.Backups.create(engine, root, name, names, VERSION));
    }
    java.nio.file.Path dir = root.resolve(name).normalize();
    if (!dir.getParent().equals(root.normalize()) || name.startsWith(".")) {
      return error(400, "invalid_request", "invalid backup name [" + name + "]");
    }
    if (parts.length == 2 && method.equals("GET")) {
      if (!java.nio.file.Files.isDirectory(dir)) {
        return error(404, "resource_not_found_exception", "no backup [" + name + "]");
      }
      return ok(io.vse.engine.Backups.verify(dir));
    }
    if (parts.length == 3 && parts[2].equals("_restore") && method.equals("POST")) {
      JsonNode b = body(ex);
      String index = b.path("index").asText(null);
      if (index == null) {
        throw new IllegalArgumentException("[index] is required");
      }
      String as = b.path("as").asText(index);
      security.authorize(who, Permission.MANAGE, as);
      if (!java.nio.file.Files.isDirectory(dir)) {
        return error(404, "resource_not_found_exception", "no backup [" + name + "]");
      }
      SearchIndex restored = io.vse.engine.Backups.restore(engine, dir, index, as);
      return ok(Map.of("acknowledged", true, "index", as, "docs", restored.docCount()));
    }
    return methodNotAllowed(method);
  }

  /** A request refused for capacity reasons: 413 or 429, optionally with Retry-After. */
  static final class Rejected extends RuntimeException {
    final int status;
    final String type;
    final long retryAfterSeconds;

    Rejected(int status, String type, String message, long retryAfterSeconds) {
      super(message, null, false, false);
      this.status = status;
      this.type = type;
      this.retryAfterSeconds = retryAfterSeconds;
    }
  }

  private interface Action {
    Response run() throws IOException;
  }

  /** Runs {@code action} holding one of {@code slots}, waiting at most the queue timeout. */
  private Response withSlot(java.util.concurrent.Semaphore slots, String what, Action action)
      throws IOException {
    boolean acquired;
    try {
      acquired = slots.tryAcquire(limits.queueTimeoutMillis(),
          java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      acquired = false;
    }
    if (!acquired) {
      throw new Rejected(429, "es_rejected_execution_exception", "too many concurrent " + what
          + " requests (limit " + (what.equals("search") ? limits.maxConcurrentSearches()
          : limits.maxConcurrentWrites()) + "); retry shortly", 1);
    }
    try {
      return action.run();
    } finally {
      slots.release();
    }
  }

  private void rateLimit(RateLimiter limiter, String client, String what) {
    long wait = limiter.acquire(client, System.nanoTime());
    if (wait > 0) {
      throw new Rejected(429, "rate_limited_exception", "rate limit for " + what
          + " exceeded; retry in " + wait + " s", wait);
    }
  }

  private void checkMemory() {
    String why = memory.check();
    if (why != null) {
      throw new Rejected(429, "circuit_breaking_exception", why
          + "; writes and benchmarks are paused until memory is freed", 5);
    }
  }

  private String clientKey(HttpExchange ex) {
    if (trustForwardedFor) {
      String fwd = ex.getRequestHeaders().getFirst("X-Forwarded-For");
      if (fwd != null && !fwd.isBlank()) {
        return fwd.split(",")[0].trim();
      }
    }
    return ex.getRemoteAddress().getAddress().getHostAddress();
  }

  /** Graph construction limits, applied when an index is created over HTTP. */
  private IndexSettings checkIndexSettings(IndexSettings s) {
    if (s.hnsw().m() > limits.maxHnswM()) {
      throw new IllegalArgumentException("m must be <= " + limits.maxHnswM() + " on this server");
    }
    if (s.hnsw().efConstruction() > limits.maxEfConstruction()) {
      throw new IllegalArgumentException("ef_construction must be <= "
          + limits.maxEfConstruction() + " on this server");
    }
    if (s.ivf().nlist() > limits.maxIvfNlist()) {
      throw new IllegalArgumentException("nlist must be <= " + limits.maxIvfNlist()
          + " on this server");
    }
    return s;
  }

  /** The permission an index-level action needs. */
  static Permission permission(String action, String method) {
    return switch (action) {
      case "_doc" -> method.equals("GET") || method.equals("HEAD") ? Permission.READ
          : Permission.WRITE;
      case "_bulk", "_flush" -> Permission.WRITE;
      case "_forcemerge" -> Permission.MANAGE;
      default -> Permission.READ; // _search, _stats, _count, and unknown actions (400 later)
    };
  }

  private Response bench(HttpExchange ex, String method, String[] parts) throws IOException {
    if (parts.length == 1) {
      return switch (method) {
        case "POST" -> {
          BenchmarkSpec spec = BenchmarkSpec.fromJson(body(ex)).checkLimits(limits.benchMaxN(),
              limits.benchMaxDims(), limits.benchMaxValues(), limits.benchMaxQueries(),
              limits.benchMaxConfigs());
          yield new Response(202, BenchmarkJobs.view(benchmarks.submit(spec), false));
        }
        case "GET" -> ok(Map.of("jobs",
            benchmarks.all().stream().map(j -> BenchmarkJobs.view(j, false)).toList()));
        default -> methodNotAllowed(method);
      };
    }
    if (parts[1].equals("_defaults")) {
      BenchmarkSpec d = BenchmarkSpec.defaults(Math.min(20_000, limits.benchMaxN()),
          Math.min(64, limits.benchMaxDims()));
      Map<String, Object> lim = new java.util.LinkedHashMap<>();
      lim.put("max_n", limits.benchMaxN());
      lim.put("max_dims", limits.benchMaxDims());
      lim.put("max_values", limits.benchMaxValues());
      lim.put("max_queries", limits.benchMaxQueries());
      lim.put("max_configs", limits.benchMaxConfigs());
      lim.put("timeout_ms", limits.benchTimeoutMillis());
      lim.put("explorer_max_points", limits.explorerMaxPoints());
      lim.put("cores", Runtime.getRuntime().availableProcessors());
      return ok(Map.of("spec", d, "limits", lim));
    }
    BenchmarkJobs.Job job = benchmarks.get(parts[1]);
    if (job == null) {
      return error(404, "resource_not_found_exception", "no benchmark [" + parts[1] + "]");
    }
    return switch (method) {
      case "GET" -> ok(BenchmarkJobs.view(job, true));
      case "DELETE" -> {
        job.cancel.set(true);
        yield ok(Map.of("acknowledged", true));
      }
      default -> methodNotAllowed(method);
    };
  }

  private Response asset(String name) throws IOException {
    if (!ASSET.matcher(name).matches()) {
      return error(404, "not_found", "no such asset [" + name + "]");
    }
    try (InputStream in = HttpApi.class.getResourceAsStream("/ui/" + name)) {
      if (in == null) {
        return error(404, "not_found", "no such asset [" + name + "]");
      }
      String type = switch (name.substring(name.lastIndexOf('.') + 1)) {
        case "html" -> "text/html; charset=UTF-8";
        case "js" -> "text/javascript; charset=UTF-8";
        case "css" -> "text/css; charset=UTF-8";
        case "svg" -> "image/svg+xml";
        default -> "image/x-icon";
      };
      return ok(new Raw(in.readAllBytes(), type));
    }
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
        // Elasticsearch would route an action naming another index there; writing it to this one
        // instead would put the document somewhere the client did not ask for.
        if (meta.hasNonNull("_index") && !meta.get("_index").asText().equals(idx.name())) {
          throw new IllegalArgumentException("bulk line " + lineNo + ": _index ["
              + meta.get("_index").asText() + "] does not match the request path [" + idx.name()
              + "]; send each index its own /{index}/_bulk request");
        }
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
        if (ops.size() > limits.maxBulkOps()) {
          throw new Rejected(413, "content_too_long_exception", "bulk request has more than "
              + limits.maxBulkOps() + " operations; split it", 0);
        }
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
    checkSearchLimits(req, idx);
    SearchResponse r = idx.search(req);
    ObjectNode resp = json.createObjectNode();
    resp.put("took", r.tookMicros() / 1000);
    resp.put("took_micros", r.tookMicros());
    resp.put("timed_out", false);
    ObjectNode hits = resp.putObject("hits");
    hits.putObject("total").put("value", r.totalHits()).put("relation", "eq");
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

  private void checkSearchLimits(SearchRequest req, SearchIndex idx) {
    int window = limits.maxResultWindow();
    if (req.size() > window) {
      throw new IllegalArgumentException("size must be <= " + window + " (max_result_window)");
    }
    if (req.knn() != null) {
      if (req.knn().k() > window) {
        throw new IllegalArgumentException("k must be <= " + window + " (max_result_window)");
      }
      if (req.knn().params().numCandidates() > limits.maxNumCandidates()) {
        throw new IllegalArgumentException("num_candidates must be <= "
            + limits.maxNumCandidates());
      }
      if (req.knn().vector().length != idx.settings().dims()) {
        throw new IllegalArgumentException("query vector has " + req.knn().vector().length
            + " dims, index [" + idx.name() + "] has " + idx.settings().dims());
      }
    }
    int fusionWindow = switch (req.fusion()) {
      case SearchRequest.Fusion.Rrf r -> r.windowSize();
      case SearchRequest.Fusion.Linear l -> l.windowSize();
    };
    if (fusionWindow > window) {
      throw new IllegalArgumentException("rank_window_size must be <= " + window);
    }
  }

  private JsonNode body(HttpExchange ex) throws IOException {
    byte[] raw = readBody(ex);
    if (raw.length == 0) {
      return json.createObjectNode();
    }
    return json.readTree(raw);
  }

  private byte[] readBody(HttpExchange ex) throws IOException {
    long max = limits.maxBodyBytes();
    String declared = ex.getRequestHeaders().getFirst("Content-Length");
    if (declared != null) {
      try {
        if (Long.parseLong(declared.trim()) > max) {
          throw new BodyTooLargeException(max); // refuse before reading a byte
        }
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("invalid Content-Length");
      }
    }
    try (InputStream in = ex.getRequestBody()) {
      byte[] data = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, max + 1));
      if (data.length > max) {
        throw new BodyTooLargeException(max);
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
    BodyTooLargeException(long max) {
      super("request body exceeds " + max + " bytes");
    }
  }
}
