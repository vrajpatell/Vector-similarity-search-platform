package io.vse.server;

import io.vse.Version;
import io.vse.engine.SearchIndex;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Request metrics and the Prometheus text exposition served at {@code GET /_metrics}.
 *
 * <p>Labels have bounded cardinality: a fixed set of route classes, status classes and error
 * types, and index names (which the operator controls). Throughput is
 * {@code rate(vse_http_requests_total[1m])}.
 */
final class Metrics {

  /** Route classes: never raw paths, so label cardinality stays fixed. */
  enum Route {
    SEARCH, DOC_WRITE, DOC_READ, BULK, BENCH, ADMIN, BACKUP, OBSERVABILITY, UI, OTHER;

    String label() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** Upper bounds in seconds, Prometheus style. */
  static final double[] BUCKETS = {0.0005, 0.001, 0.0025, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25,
      0.5, 1, 2.5, 5, 10, 30};

  private static final class Histogram {
    final LongAdder[] buckets = new LongAdder[BUCKETS.length];
    final LongAdder count = new LongAdder();
    final LongAdder sumNanos = new LongAdder();

    Histogram() {
      for (int i = 0; i < buckets.length; i++) {
        buckets[i] = new LongAdder();
      }
    }

    void observe(long nanos) {
      double s = nanos / 1e9;
      for (int i = 0; i < BUCKETS.length; i++) {
        if (s <= BUCKETS[i]) {
          buckets[i].increment();
          break;
        }
      }
      count.increment();
      sumNanos.add(nanos);
    }
  }

  private final Map<Route, Histogram> latency = new EnumMap<>(Route.class);
  private final Map<String, LongAdder> requests = new ConcurrentHashMap<>();
  private final Map<String, LongAdder> rejections = new ConcurrentHashMap<>();
  private final long startedAt = System.currentTimeMillis();

  Metrics() {
    for (Route r : Route.values()) {
      latency.put(r, new Histogram());
    }
  }

  static Route classify(String method, String[] parts) {
    if (parts.length == 0) {
      return Route.OTHER;
    }
    String first = parts[0];
    switch (first) {
      case "_health", "_metrics", "_stats", "_cat", "_cluster", "_security" -> {
        return Route.OBSERVABILITY;
      }
      case "_ui" -> {
        return Route.UI;
      }
      case "_bench", "_viz" -> {
        return Route.BENCH;
      }
      case "_backup" -> {
        return Route.BACKUP;
      }
      case "_demo" -> {
        return Route.ADMIN;
      }
      default -> { }
    }
    if (first.startsWith("_")) {
      return Route.OTHER;
    }
    if (parts.length == 1) {
      return Route.ADMIN; // create, delete, describe an index
    }
    return switch (parts[1]) {
      case "_search", "_count" -> Route.SEARCH;
      case "_bulk" -> Route.BULK;
      case "_doc" -> method.equals("GET") || method.equals("HEAD") ? Route.DOC_READ
          : Route.DOC_WRITE;
      case "_flush", "_forcemerge", "_stats" -> Route.ADMIN;
      default -> Route.OTHER;
    };
  }

  void record(Route route, int status, String errorType, long nanos) {
    latency.get(route).observe(nanos);
    String statusClass = (status / 100) + "xx";
    requests.computeIfAbsent(route.label() + "|" + statusClass, k -> new LongAdder()).increment();
    if (errorType != null && (status == 429 || status == 503 || status == 507 || status == 413)) {
      rejections.computeIfAbsent(errorType, k -> new LongAdder()).increment();
    }
  }

  /** Prometheus text format 0.0.4. {@code indices} are the indices the caller may see. */
  String render(Collection<SearchIndex> indices, Map<String, Object> disk, int unavailable,
      boolean draining) {
    StringBuilder b = new StringBuilder(8192);
    help(b, "vse_build_info", "gauge", "Build version.");
    b.append("vse_build_info{version=\"").append(escape(Version.CURRENT)).append("\"} 1\n");
    help(b, "vse_uptime_seconds", "gauge", "Seconds since the HTTP API started.");
    b.append("vse_uptime_seconds ").append((System.currentTimeMillis() - startedAt) / 1000.0)
        .append('\n');
    help(b, "vse_ready", "gauge", "1 when /_health/ready would answer 200.");
    b.append("vse_ready ").append(!draining && unavailable == 0 ? 1 : 0).append('\n');

    help(b, "vse_http_requests_total", "counter", "HTTP requests by route class and status class.");
    requests.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
      String[] k = e.getKey().split("\\|");
      b.append("vse_http_requests_total{route=\"").append(k[0]).append("\",status=\"")
          .append(k[1]).append("\"} ").append(e.getValue().sum()).append('\n');
    });
    help(b, "vse_http_request_duration_seconds", "histogram",
        "Time from routing to the response body being ready, by route class.");
    for (Route r : Route.values()) {
      Histogram h = latency.get(r);
      long count = h.count.sum();
      if (count == 0) {
        continue;
      }
      long cumulative = 0;
      for (int i = 0; i < BUCKETS.length; i++) {
        cumulative += h.buckets[i].sum();
        b.append("vse_http_request_duration_seconds_bucket{route=\"").append(r.label())
            .append("\",le=\"").append(BUCKETS[i]).append("\"} ").append(cumulative).append('\n');
      }
      b.append("vse_http_request_duration_seconds_bucket{route=\"").append(r.label())
          .append("\",le=\"+Inf\"} ").append(count).append('\n');
      b.append("vse_http_request_duration_seconds_sum{route=\"").append(r.label()).append("\"} ")
          .append(h.sumNanos.sum() / 1e9).append('\n');
      b.append("vse_http_request_duration_seconds_count{route=\"").append(r.label()).append("\"} ")
          .append(count).append('\n');
    }
    help(b, "vse_http_rejections_total", "counter",
        "Requests refused for capacity: rate limits, queues, memory, disk, body size.");
    rejections.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e ->
        b.append("vse_http_rejections_total{type=\"").append(escape(e.getKey())).append("\"} ")
            .append(e.getValue().sum()).append('\n'));

    jvm(b);

    help(b, "vse_disk_free_bytes", "gauge", "Usable bytes on the data volume (-1 in memory).");
    b.append("vse_disk_free_bytes ").append(number(disk.get("free_bytes"), -1)).append('\n');
    help(b, "vse_disk_writes_blocked", "gauge", "1 while writes are refused for low disk.");
    b.append("vse_disk_writes_blocked ")
        .append(Boolean.TRUE.equals(disk.get("writes_blocked")) ? 1 : 0).append('\n');
    help(b, "vse_indices_unavailable", "gauge", "Indices that failed to open.");
    b.append("vse_indices_unavailable ").append(unavailable).append('\n');

    indices(b, indices);
    return b.toString();
  }

  private static void jvm(StringBuilder b) {
    MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
    help(b, "vse_jvm_heap_used_bytes", "gauge", "JVM heap in use.");
    b.append("vse_jvm_heap_used_bytes ").append(heap.getUsed()).append('\n');
    help(b, "vse_jvm_heap_committed_bytes", "gauge", "JVM heap committed.");
    b.append("vse_jvm_heap_committed_bytes ").append(heap.getCommitted()).append('\n');
    help(b, "vse_jvm_heap_max_bytes", "gauge", "JVM heap limit.");
    b.append("vse_jvm_heap_max_bytes ").append(heap.getMax()).append('\n');
    help(b, "vse_jvm_gc_collections_total", "counter", "Collections by collector.");
    for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
      b.append("vse_jvm_gc_collections_total{gc=\"").append(escape(gc.getName())).append("\"} ")
          .append(Math.max(0, gc.getCollectionCount())).append('\n');
    }
    help(b, "vse_jvm_gc_seconds_total", "counter", "Time spent collecting, by collector.");
    for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
      b.append("vse_jvm_gc_seconds_total{gc=\"").append(escape(gc.getName())).append("\"} ")
          .append(Math.max(0, gc.getCollectionTime()) / 1000.0).append('\n');
    }
    help(b, "vse_jvm_threads", "gauge", "Live platform threads.");
    b.append("vse_jvm_threads ").append(ManagementFactory.getThreadMXBean().getThreadCount())
        .append('\n');
  }

  @SuppressWarnings("unchecked")
  private static void indices(StringBuilder b, Collection<SearchIndex> indices) {
    String[][] gauges = {
        {"vse_index_docs", "gauge", "Live documents.", "docs", "count"},
        {"vse_index_deleted_docs", "gauge", "Deleted documents not yet merged away.", "docs",
            "deleted"},
        {"vse_index_vector_working_set_bytes", "gauge",
            "Estimated bytes a search touches (graph or codes, plus vectors).", "vectors",
            "hot_bytes"},
        {"vse_index_vector_raw_bytes", "gauge", "Bytes of full-precision vectors.", "vectors",
            "raw_vector_bytes"},
        {"vse_index_metadata_bytes", "gauge", "Estimated heap held by metadata postings.",
            "metadata", "estimated_bytes"},
        {"vse_index_operations_index_total", "counter", "Documents indexed.", "operations",
            "index_total"},
        {"vse_index_operations_delete_total", "counter", "Documents deleted.", "operations",
            "delete_total"},
        {"vse_index_operations_search_total", "counter", "Searches served.", "operations",
            "search_total"},
        {"vse_wal_size_bytes", "gauge", "Write-ahead log size since the last snapshot.",
            "translog", "size_bytes"},
        {"vse_wal_fsyncs_total", "counter", "Write-ahead log fsyncs.", "translog", "fsyncs"},
        {"vse_snapshot_total", "counter", "Snapshots written.", "snapshot", "count"},
        {"vse_snapshot_failures_total", "counter", "Snapshot attempts that failed.", "snapshot",
            "failures"},
        {"vse_snapshot_size_bytes", "gauge", "Size of the current snapshot.", "snapshot",
            "size_bytes"},
        {"vse_snapshot_last_duration_seconds", "gauge",
            "Duration of the last successful snapshot (-1 when none).", "snapshot",
            "last_duration_ms"},
        {"vse_snapshot_last_success_timestamp_seconds", "gauge",
            "Unix time of the last successful snapshot (0 when none).", "snapshot",
            "last_success_epoch_ms"},
    };
    java.util.List<Map.Entry<String, Map<String, Object>>> stats = indices.stream()
        .map(i -> Map.entry(i.name(), i.stats()))
        .sorted(Map.Entry.comparingByKey()).toList();
    for (String[] g : gauges) {
      help(b, g[0], g[1], g[2]);
      boolean millis = g[4].endsWith("_ms");
      for (var e : stats) {
        Object section = e.getValue().get(g[3]);
        if (!(section instanceof Map<?, ?> m) || !m.containsKey(g[4])) {
          continue; // e.g. no translog or snapshot for an in-memory index
        }
        double v = number(((Map<String, Object>) m).get(g[4]), 0);
        b.append(g[0]).append("{index=\"").append(escape(e.getKey())).append("\"} ")
            .append(millis ? (v < 0 ? (Object) (-1) : v / 1000.0) : (Object) (long) v).append('\n');
      }
    }
  }

  private static double number(Object o, double def) {
    return o instanceof Number n ? n.doubleValue() : def;
  }

  private static void help(StringBuilder b, String name, String type, String help) {
    b.append("# HELP ").append(name).append(' ').append(help).append('\n');
    b.append("# TYPE ").append(name).append(' ').append(type).append('\n');
  }

  static String escape(String s) {
    return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
  }
}
