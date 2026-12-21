package io.vse.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Checks a {@link ReportBench} report against {@code bench/thresholds.json}.
 *
 * <p>Failures: a wrong schema, a missing configuration, series, selectivity or strategy, a
 * missing or non-finite metric, an impossible value (recall outside [0, 1], p50 > p95 > p99,
 * non-positive QPS, a filter that does not match its selectivity), or recall below a threshold.
 * Throughput thresholds only produce warnings: shared CI runners are too noisy to gate on.
 *
 * <pre>
 * java -cp target/vse.jar io.vse.bench.ReportValidator bench-report.json bench/thresholds.json
 * </pre>
 *
 * Exit status: 0 when valid, 1 when not, 2 on bad arguments or unreadable files.
 */
public final class ReportValidator {

  static final String[] METRICS = {"recall_at_1", "recall_at_10", "recall_at_100", "qps",
      "p50_ms", "p95_ms", "p99_ms", "vectors_scored", "build_s", "working_set_mb", "heap_mb",
      "gc_overhead", "timed_queries"};

  /** Outcome: errors fail the check; warnings are advisory. */
  public record Result(List<String> errors, List<String> warnings, int rowsChecked) {
    public boolean ok() {
      return errors.isEmpty();
    }
  }

  private ReportValidator() {}

  public static void main(String[] args) {
    if (args.length != 2) {
      System.err.println("usage: ReportValidator <report.json> <thresholds.json>");
      System.exit(2);
    }
    Result r;
    try {
      ObjectMapper om = new ObjectMapper();
      r = validate(om.readTree(Path.of(args[0]).toFile()), om.readTree(Path.of(args[1]).toFile()));
    } catch (IOException e) {
      System.err.println("cannot read input: " + e.getMessage());
      System.exit(2);
      return;
    }
    for (String w : r.warnings()) {
      System.out.println("WARN  " + w);
    }
    for (String e : r.errors()) {
      System.out.println("FAIL  " + e);
    }
    System.out.printf("%s: %d rows checked, %d failures, %d advisory warnings%n",
        r.ok() ? "OK" : "INVALID", r.rowsChecked(), r.errors().size(), r.warnings().size());
    System.exit(r.ok() ? 0 : 1);
  }

  public static Result validate(JsonNode report, JsonNode thresholds) {
    List<String> errors = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    int rows = 0;
    String schema = thresholds.path("schema").asText(ReportBench.SCHEMA);
    if (!schema.equals(report.path("schema").asText())) {
      errors.add("schema is '" + report.path("schema").asText() + "', expected '" + schema + "'");
      return new Result(errors, warnings, 0);
    }
    JsonNode configs = report.path("configs");
    if (!configs.isArray() || configs.isEmpty()) {
      errors.add("report has no configs");
      return new Result(errors, warnings, 0);
    }
    int minQueries = thresholds.path("min_queries").asInt(1);
    for (JsonNode want : thresholds.path("required_configs")) {
      // "5000x64" means the core suite; {"name": ..., "suite": "planner"} names another suite.
      String name = want.isObject() ? want.path("name").asText() : want.asText();
      String suite = want.isObject() ? want.path("suite").asText("core") : "core";
      JsonNode cfg = find(configs, name, suite);
      if (cfg == null) {
        errors.add("missing " + suite + " config " + name);
        continue;
      }
      if (!suite.equals("core")) {
        if (cfg.path("queries").asInt() < minQueries) {
          errors.add(name + ": " + cfg.path("queries").asInt() + " queries, need " + minQueries);
        }
        continue;
      }
      if (cfg.path("queries").asInt() < minQueries) {
        errors.add(name + ": " + cfg.path("queries").asInt() + " queries, need " + minQueries);
      }
      for (JsonNode s : thresholds.path("required_series")) {
        if (rowsOf(cfg, "ann", s.asText(), null).isEmpty()) {
          errors.add(name + ": no rows for series " + s.asText());
        }
      }
      for (JsonNode sel : thresholds.path("required_selectivities")) {
        for (JsonNode strat : thresholds.path("required_strategies")) {
          boolean found = false;
          for (JsonNode row : cfg.path("rows")) {
            if (row.path("suite").asText().equals("filter")
                && row.path("value").asText().equals(strat.asText())
                && Math.abs(row.path("selectivity").asDouble(-1) - sel.asDouble()) < 1e-9) {
              found = true;
            }
          }
          if (!found) {
            errors.add(String.format(Locale.ROOT, "%s: no filter row for strategy %s at %s",
                name, strat.asText(), sel.asText()));
          }
        }
      }
    }
    for (JsonNode cfg : configs) {
      String name = cfg.path("name").asText("?") + "/" + cfg.path("suite").asText("?");
      int n = cfg.path("n").asInt();
      int queries = cfg.path("queries").asInt();
      if (!cfg.path("rows").isArray() || cfg.path("rows").isEmpty()) {
        errors.add(name + ": no rows");
        continue;
      }
      for (JsonNode row : cfg.path("rows")) {
        rows++;
        checkRow(name + " " + label(row), row, n, queries, errors);
      }
      for (JsonNode t : thresholds.path("recall")) {
        if (!t.path("suite").asText("core").equals(cfg.path("suite").asText())
            || (t.has("config") && !t.path("config").asText().equals(cfg.path("name").asText()))) {
          continue;
        }
        List<JsonNode> matched = select(cfg, t);
        if (matched.isEmpty() && t.path("required").asBoolean(true)) {
          errors.add(name + ": no rows match recall threshold " + t);
        }
        String metric = t.path("metric").asText("recall_at_10");
        double min = t.path("min").asDouble();
        for (JsonNode row : matched) {
          double v = row.path(metric).asDouble(Double.NaN);
          if (!(v >= min - 1e-9)) {
            errors.add(String.format(Locale.ROOT, "%s %s: %s = %.4f < %.4f (%s)", name,
                label(row), metric, v, min, t.path("why").asText("")));
          }
        }
      }
      for (JsonNode t : thresholds.path("qps_advisory")) {
        if (t.has("config") && !t.path("config").asText().equals(cfg.path("name").asText())) {
          continue;
        }
        if (!t.path("suite").asText("core").equals(cfg.path("suite").asText())) {
          continue;
        }
        for (JsonNode row : select(cfg, t)) {
          double qps = row.path("qps").asDouble();
          if (qps < t.path("min_qps").asDouble()) {
            warnings.add(String.format(Locale.ROOT, "%s %s: qps %.0f below advisory %.0f", name,
                label(row), qps, t.path("min_qps").asDouble()));
          }
        }
      }
    }
    return new Result(errors, warnings, rows);
  }

  static void checkRow(String where, JsonNode row, int n, int queries, List<String> errors) {
    for (String m : METRICS) {
      JsonNode v = row.get(m);
      if (v == null || !v.isNumber() || !Double.isFinite(v.asDouble())) {
        errors.add(where + ": metric " + m + " missing or not a finite number");
        return;
      }
    }
    for (String m : new String[] {"recall_at_1", "recall_at_10", "recall_at_100"}) {
      double r = row.path(m).asDouble();
      if (r < 0 || r > 1) {
        errors.add(where + ": " + m + " = " + r + " outside [0, 1]");
      }
    }
    double p50 = row.path("p50_ms").asDouble();
    double p95 = row.path("p95_ms").asDouble();
    double p99 = row.path("p99_ms").asDouble();
    if (p50 <= 0 || p50 > p95 || p95 > p99) {
      errors.add(String.format(Locale.ROOT, "%s: percentiles not ordered (p50 %.4f, p95 %.4f,"
          + " p99 %.4f)", where, p50, p95, p99));
    }
    if (row.path("qps").asDouble() <= 0) {
      errors.add(where + ": qps must be positive");
    }
    if (row.path("timed_queries").asInt() < queries) {
      errors.add(where + ": timed " + row.path("timed_queries").asInt() + " queries, fewer than "
          + queries);
    }
    if (row.path("vectors_scored").asDouble() < 0 || row.path("build_s").asDouble() < 0
        || row.path("working_set_mb").asDouble() <= 0) {
      errors.add(where + ": negative work, build time or working set");
    }
    double gc = row.path("gc_overhead").asDouble();
    if (gc < 0 || gc > 1) {
      errors.add(where + ": gc_overhead " + gc + " outside [0, 1]");
    }
    if (row.has("selectivity")) {
      double sel = row.path("selectivity").asDouble();
      int matches = row.path("filter_matches").asInt(-1);
      // A uniform attribute: allow 5 standard deviations of binomial noise plus one document.
      double sd = Math.sqrt(n * sel * (1 - sel));
      if (matches < 0 || Math.abs(matches - n * sel) > 5 * sd + 1) {
        errors.add(String.format(Locale.ROOT, "%s: filter matched %d documents, expected about"
            + " %.0f for selectivity %s", where, matches, n * sel, sel));
      }
    }
  }

  private static List<JsonNode> select(JsonNode cfg, JsonNode t) {
    List<JsonNode> out = new ArrayList<>();
    for (JsonNode row : cfg.path("rows")) {
      if (matches(row, t, "series") && matches(row, t, "value") && matches(row, t, "filter")
          && matches(row, t, "knob") && (!t.has("row_suite")
              || t.path("row_suite").asText().equals(row.path("suite").asText()))
          && (!t.has("selectivity")
              || Math.abs(t.path("selectivity").asDouble() - row.path("selectivity").asDouble(-1))
                  < 1e-9)
          && (!t.has("threads") || t.path("threads").asInt() == row.path("threads").asInt())) {
        out.add(row);
      }
    }
    return out;
  }

  private static boolean matches(JsonNode row, JsonNode t, String field) {
    return !t.has(field) || t.path(field).asText().equals(row.path(field).asText());
  }

  private static List<JsonNode> rowsOf(JsonNode cfg, String suite, String series, String value) {
    List<JsonNode> out = new ArrayList<>();
    for (JsonNode row : cfg.path("rows")) {
      if (row.path("suite").asText().equals(suite) && row.path("series").asText().equals(series)
          && (value == null || row.path("value").asText().equals(value))) {
        out.add(row);
      }
    }
    return out;
  }

  private static JsonNode find(JsonNode configs, String name, String suite) {
    for (JsonNode c : configs) {
      if (c.path("name").asText().equals(name) && c.path("suite").asText().equals(suite)) {
        return c;
      }
    }
    return null;
  }

  private static String label(JsonNode row) {
    StringBuilder b = new StringBuilder("[").append(row.path("series").asText()).append(' ')
        .append(row.path("knob").asText()).append('=').append(row.path("value").asText());
    if (row.has("selectivity")) {
      b.append(" sel=").append(row.path("selectivity").asText());
    }
    if (row.has("filter")) {
      b.append(' ').append(row.path("filter").asText());
    }
    if (row.has("threads")) {
      b.append(" t=").append(row.path("threads").asText());
    }
    return b.append(']').toString();
  }
}
