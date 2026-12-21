package io.vse.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The benchmark gate: a real (small) report passes, and each kind of defect CI must catch makes
 * it fail. The committed v0.2 report must pass the committed thresholds.
 */
class ReportValidatorTest {

  private static final ObjectMapper OM = new ObjectMapper();
  private static JsonNode report;

  private static final String THRESHOLDS = """
      {"schema": "vse-bench-report/1", "min_queries": 40,
       "required_configs": ["1500x16"],
       "required_series": ["Exact", "HNSW", "IVF int8"],
       "required_selectivities": [0.5, 0.05],
       "required_strategies": ["auto", "exact", "filtered_traversal", "two_hop"],
       "recall": [
         {"series": "Exact", "metric": "recall_at_10", "min": 1.0, "why": "exact is exact"},
         {"row_suite": "filter", "value": "exact", "metric": "recall_at_10", "min": 1.0},
         {"series": "HNSW", "knob": "ef", "value": "100", "metric": "recall_at_10", "min": 0.9}
       ],
       "qps_advisory": [{"series": "Exact", "min_qps": 1e12}]}
      """;

  @BeforeAll
  static void runSmallReport() throws Exception {
    Map<String, Object> r = ReportBench.run(Map.of("configs", "1500x16", "queries", "40",
        "threads", "2", "selectivities", "0.5,0.05", "suite", "core"));
    report = OM.valueToTree(r);
  }

  private static ReportValidator.Result check(JsonNode rep) throws Exception {
    return ReportValidator.validate(rep, OM.readTree(THRESHOLDS));
  }

  private static ObjectNode copy() {
    return report.deepCopy();
  }

  private static ObjectNode firstRow(ObjectNode rep, String series) {
    for (JsonNode row : rep.path("configs").get(0).path("rows")) {
      if (row.path("series").asText().equals(series)) {
        return (ObjectNode) row;
      }
    }
    throw new AssertionError("no row for " + series);
  }

  @Test
  void realReportPassesAndQpsIsOnlyAdvisory() throws Exception {
    ReportValidator.Result r = check(report);
    assertTrue(r.ok(), () -> r.errors().toString());
    // 2 ANN series sweeps + exact + 2 selectivities x 4 strategies
    assertEquals(1 + ReportBench.EF.length + ReportBench.NPROBE.length + 8, r.rowsChecked());
    assertFalse(r.warnings().isEmpty(), "an impossible QPS floor must warn, not fail");
  }

  @Test
  void rowsAnsweredByExactScanHavePerfectRecall() {
    for (JsonNode row : report.path("configs").get(0).path("rows")) {
      if (row.path("strategy_used").asText().startsWith("exact")) {
        assertEquals(1.0, row.path("recall_at_10").asDouble(), row.toString());
        assertEquals(1.0, row.path("recall_at_100").asDouble(), row.toString());
      }
    }
  }

  @Test
  void missingConfigFails() throws Exception {
    ObjectNode rep = copy();
    ((ObjectNode) rep.path("configs").get(0)).put("name", "999x16");
    assertTrue(check(rep).errors().stream().anyMatch(e -> e.contains("missing core config")));
  }

  @Test
  void emptyOrWrongSchemaFails() throws Exception {
    ObjectNode rep = copy();
    rep.put("schema", "something-else");
    assertFalse(check(rep).ok());
    ObjectNode empty = copy();
    empty.set("configs", OM.createArrayNode());
    assertFalse(check(empty).ok());
  }

  @Test
  void missingStrategyOrSeriesFails() throws Exception {
    ObjectNode rep = copy();
    ArrayNode rows = (ArrayNode) rep.path("configs").get(0).path("rows");
    for (int i = rows.size() - 1; i >= 0; i--) {
      if (rows.get(i).path("value").asText().equals("two_hop")
          || rows.get(i).path("series").asText().equals("IVF int8")) {
        rows.remove(i);
      }
    }
    var errors = check(rep).errors();
    assertTrue(errors.stream().anyMatch(e -> e.contains("strategy two_hop")), errors::toString);
    assertTrue(errors.stream().anyMatch(e -> e.contains("series IVF int8")), errors::toString);
  }

  @Test
  void invalidMetricsFail() throws Exception {
    ObjectNode rep = copy();
    firstRow(rep, "Exact").remove("p95_ms");
    assertTrue(check(rep).errors().stream().anyMatch(e -> e.contains("p95_ms missing")));

    rep = copy();
    firstRow(rep, "Exact").put("recall_at_1", 1.5);
    assertTrue(check(rep).errors().stream().anyMatch(e -> e.contains("outside [0, 1]")));

    rep = copy();
    ObjectNode row = firstRow(rep, "HNSW");
    row.put("p99_ms", row.path("p50_ms").asDouble() / 2);
    assertTrue(check(rep).errors().stream().anyMatch(e -> e.contains("not ordered")));

    rep = copy();
    firstRow(rep, "HNSW").put("qps", Double.NaN);
    assertFalse(check(rep).ok());

    rep = copy();
    firstRow(rep, "HNSW").put("qps", 0);
    assertTrue(check(rep).errors().stream().anyMatch(e -> e.contains("qps must be positive")));
  }

  @Test
  void filterThatDoesNotMatchItsSelectivityFails() throws Exception {
    ObjectNode rep = copy();
    for (JsonNode row : rep.path("configs").get(0).path("rows")) {
      if (row.has("selectivity")) {
        ((ObjectNode) row).put("filter_matches", 3);
        break;
      }
    }
    assertTrue(check(rep).errors().stream().anyMatch(e -> e.contains("filter matched 3")));
  }

  @Test
  void recallBelowThresholdFails() throws Exception {
    ObjectNode rep = copy();
    for (JsonNode row : rep.path("configs").get(0).path("rows")) {
      if (row.path("knob").asText().equals("ef") && row.path("value").asText().equals("100")) {
        ((ObjectNode) row).put("recall_at_10", 0.5);
      }
    }
    assertTrue(check(rep).errors().stream().anyMatch(e -> e.contains("recall_at_10 = 0.5000")));
  }

  @Test
  void committedPlannerReportPassesPlannerThresholds() throws Exception {
    Path committed = Path.of("docs/results/bench-report-v0.2.0-dev-planner.json");
    ReportValidator.Result r = ReportValidator.validate(OM.readTree(committed.toFile()),
        OM.readTree(Path.of("bench/thresholds-planner.json").toFile()));
    assertTrue(r.ok(), () -> r.errors().toString());
    // 2 sizes x 2 data shapes x 2 thread counts x 2 filter kinds x 4 selectivities x 5 rows
    assertEquals(320, r.rowsChecked());
  }

  @Test
  void committedReportPassesCommittedThresholds() throws Exception {
    Path committed = Path.of("docs/results/bench-report-v0.2.0-dev-core.json");
    Path thresholds = Path.of("bench/thresholds.json");
    assertTrue(Files.exists(committed) && Files.exists(thresholds));
    ReportValidator.Result r = ReportValidator.validate(OM.readTree(committed.toFile()),
        OM.readTree(thresholds.toFile()));
    assertTrue(r.ok(), () -> r.errors().toString());
  }
}
