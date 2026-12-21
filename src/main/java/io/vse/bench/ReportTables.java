package io.vse.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Renders a {@link ReportBench} report as markdown: the tables in {@code docs/BENCHMARKS.md} and
 * the CI step summary are generated from the JSON, never typed by hand.
 *
 * <pre>
 * java -cp target/vse.jar io.vse.bench.ReportTables bench-report.json &gt; bench.md
 * </pre>
 */
public final class ReportTables {

  private ReportTables() {}

  public static void main(String[] args) throws IOException {
    if (args.length != 1) {
      System.err.println("usage: ReportTables <report.json>");
      System.exit(2);
    }
    System.out.print(render(new ObjectMapper().readTree(Path.of(args[0]).toFile())));
  }

  public static String render(JsonNode report) {
    StringBuilder b = new StringBuilder();
    JsonNode env = report.path("environment");
    JsonNode p = report.path("parameters");
    b.append(String.format(Locale.ROOT, "vse %s, %s, %s, %d cores, max heap %d MB. %d queries,"
            + " k=%d, seed %d, ground truth: %s.%n%n", report.path("vse_version").asText(),
        env.path("java").asText(), env.path("os").asText(), env.path("cores").asInt(),
        env.path("max_heap_mb").asInt(), p.path("queries").asInt(), p.path("k").asInt(),
        p.path("seed").asLong(), p.path("ground_truth").asText()));
    for (JsonNode cfg : report.path("configs")) {
      if (cfg.path("suite").asText().equals("core")) {
        core(b, cfg);
      } else {
        planner(b, cfg);
      }
    }
    return b.toString();
  }

  private static void core(StringBuilder b, JsonNode cfg) {
    b.append(String.format(Locale.ROOT, "#### %s (%sspread %s, %d threads)%n%n",
        cfg.path("name").asText(), shape(cfg), cfg.at("/data/spread").asText(),
        cfg.path("threads").asInt()));
    b.append("| series | knob | R@1 | R@10 | R@100 | QPS | p50 ms | p95 ms | p99 ms | scored/q"
        + " | build s | heap MB | working set MB | GC % |\n");
    b.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
    for (JsonNode r : cfg.path("rows")) {
      if (r.path("suite").asText().equals("ann")) {
        b.append(String.format(Locale.ROOT, "| %s | %s | %s |%n", r.path("series").asText(),
            r.path("knob").asText().equals("scan") ? "-" : r.path("knob").asText() + "="
                + r.path("value").asText(), metrics(r, true)));
      }
    }
    b.append('\n');
    b.append("| selectivity | strategy | used | R@1 | R@10 | R@100 | QPS | p50 ms | p95 ms | p99 ms"
        + " | scored/q |\n");
    b.append("|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|\n");
    for (JsonNode r : cfg.path("rows")) {
      if (r.path("suite").asText().equals("filter")) {
        b.append(String.format(Locale.ROOT, "| %s | %s | %s | %s |%n", pct(r), r.path("value")
            .asText(), used(r), metrics(r, false)));
      }
    }
    JsonNode md = cfg.path("metadata");
    if (!md.isMissingNode()) {
      b.append(String.format(Locale.ROOT, "%nMetadata postings for %s: %s MB estimated, built in"
          + " %s ms.%n", md.path("fields").toString().replace("\"", ""),
          md.path("estimated_mb").asText(), md.path("build_ms").asText()));
    }
    b.append('\n');
  }

  /**
   * One line per (threads, filter, selectivity): AUTO's choice next to the fastest forced
   * strategy and the {@code exact_cost_ratio = 0} planner.
   */
  private static void planner(StringBuilder b, JsonNode cfg) {
    b.append(String.format(Locale.ROOT, "#### Planner: %s (%sspread %s)%n%n",
        cfg.path("name").asText(), shape(cfg), cfg.at("/data/spread").asText()));
    b.append("| threads | filter | selectivity | AUTO picks | AUTO QPS | AUTO R@10 | best forced |"
        + " best QPS | best R@10 | AUTO / best | ratio=0 picks | ratio=0 QPS | ratio=0 R@10 |\n");
    b.append("|---:|---|---:|---|---:|---:|---|---:|---:|---:|---|---:|---:|\n");
    Map<String, List<JsonNode>> groups = new LinkedHashMap<>();
    for (JsonNode r : cfg.path("rows")) {
      groups.computeIfAbsent(r.path("threads").asText() + "|" + r.path("filter").asText() + "|"
          + r.path("selectivity").asText(), k -> new ArrayList<>()).add(r);
    }
    for (List<JsonNode> g : groups.values()) {
      JsonNode auto = null;
      JsonNode legacy = null;
      JsonNode best = null;
      for (JsonNode r : g) {
        boolean isLegacy = r.path("series").asText().contains("exact_cost_ratio=0");
        if (isLegacy) {
          legacy = r;
        } else if (r.path("value").asText().equals("auto")) {
          auto = r;
        } else if (r.path("recall_at_10").asDouble() >= 0.9
            && (best == null || r.path("qps").asDouble() > best.path("qps").asDouble())) {
          best = r;
        }
      }
      if (auto == null || legacy == null || best == null) {
        continue;
      }
      b.append(String.format(Locale.ROOT,
          "| %d | %s | %s | %s | %.0f | %.3f | %s | %.0f | %.3f | %.2f%s | %s | %.0f | %.3f |%n",
          auto.path("threads").asInt(), auto.path("filter").asText(), pct(auto), used(auto),
          auto.path("qps").asDouble(), auto.path("recall_at_10").asDouble(),
          best.path("value").asText(), best.path("qps").asDouble(),
          best.path("recall_at_10").asDouble(),
          auto.path("qps").asDouble() / best.path("qps").asDouble(),
          auto.path("recall_at_10").asDouble() < best.path("recall_at_10").asDouble() - 0.02
              ? " (lower recall)" : "", used(legacy),
          legacy.path("qps").asDouble(), legacy.path("recall_at_10").asDouble()));
    }
    b.append("\nBest forced = the fastest of exact, filtered_traversal and two_hop with R@10 >= 0.9."
        + " AUTO / best near 1.0 means the planner picked the right strategy; \"lower recall\""
        + " marks rows where AUTO is more than 0.02 below it.\n\n");
  }

  /** "clustered, " or "" for reports written before the field existed. */
  private static String shape(JsonNode cfg) {
    String s = cfg.at("/data/shape").asText("");
    return s.isEmpty() ? "" : s.replace('_', '-') + ", ";
  }

  private static String metrics(JsonNode r, boolean withCost) {
    String s = String.format(Locale.ROOT, "%.3f | %.3f | %.3f | %.0f | %.3f | %.3f | %.3f | %.0f",
        r.path("recall_at_1").asDouble(), r.path("recall_at_10").asDouble(),
        r.path("recall_at_100").asDouble(), r.path("qps").asDouble(), r.path("p50_ms").asDouble(),
        r.path("p95_ms").asDouble(), r.path("p99_ms").asDouble(),
        r.path("vectors_scored").asDouble());
    if (withCost) {
      s += String.format(Locale.ROOT, " | %.1f | %.1f | %.1f | %.1f", r.path("build_s").asDouble(),
          r.path("heap_mb").asDouble(), r.path("working_set_mb").asDouble(),
          r.path("gc_overhead").asDouble() * 100);
    }
    return s;
  }

  private static String pct(JsonNode r) {
    double s = r.path("selectivity").asDouble() * 100;
    return s == Math.rint(s) ? String.format(Locale.ROOT, "%.0f%%", s)
        : String.format(Locale.ROOT, "%.1f%%", s);
  }

  private static String used(JsonNode r) {
    return used(r.path("strategy_used").asText());
  }

  /** {@code hnsw(two_hop)->exact} becomes {@code two_hop -> exact}; {@code exact(filter=9)} exact. */
  static String used(String u) {
    int arrow = u.indexOf("->");
    if (arrow > 0) {
      return used(u.substring(0, arrow)) + " -> " + used(u.substring(arrow + 2));
    }
    if (u.startsWith("exact")) {
      return "exact";
    }
    int open = u.indexOf('(');
    return open > 0 ? u.substring(open + 1, u.indexOf(')', open)) : u;
  }
}
