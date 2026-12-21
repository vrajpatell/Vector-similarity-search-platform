package io.vse.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.core.VectorSimilarity;
import io.vse.search.Filter;
import io.vse.storage.Durability;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Checks every metadata filter against a brute-force evaluator over the live documents, through
 * inserts, updates, deletes, concurrent writers, flush, force merge and restart. The reference
 * is the per-document semantics the engine had before postings became adaptive.
 */
class MetadataFilterReferenceTest {

  @TempDir
  Path dir;

  // --- brute-force reference --------------------------------------------------------------------

  static boolean matches(Document d, Filter f) {
    return switch (f) {
      case Filter.Term t -> termMatches(d.fields().get(t.field()), t.value());
      case Filter.Terms t -> t.values().stream()
          .anyMatch(v -> termMatches(d.fields().get(t.field()), v));
      case Filter.Range r -> {
        for (Object v : MetadataIndex.values(d.fields().get(r.field()))) {
          if (v instanceof Number num) {
            double x = num.doubleValue();
            if ((r.gte() == null || x >= r.gte()) && (r.gt() == null || x > r.gt())
                && (r.lte() == null || x <= r.lte()) && (r.lt() == null || x < r.lt())) {
              yield true;
            }
          }
        }
        yield false;
      }
      case Filter.Exists e -> d.fields().get(e.field()) != null
          || ("text".equals(e.field()) && d.text() != null)
          || ("vector".equals(e.field()) && d.vector() != null);
      case Filter.Bool b -> b.must().stream().allMatch(m -> matches(d, m))
          && (b.should().isEmpty() || b.should().stream().anyMatch(s -> matches(d, s)))
          && b.mustNot().stream().noneMatch(m -> matches(d, m));
    };
  }

  static boolean termMatches(Object fieldValue, Object query) {
    List<String> have = MetadataIndex.keywordValues(fieldValue);
    for (String q : MetadataIndex.keywordValues(query)) {
      if (have.contains(q)) {
        return true;
      }
    }
    return false;
  }

  static Set<String> expected(Map<String, Document> live, Filter f) {
    Set<String> out = new HashSet<>();
    for (Document d : live.values()) {
      if (matches(d, f)) {
        out.add(d.id());
      }
    }
    return out;
  }

  // --- random documents and filters -------------------------------------------------------------

  static final String[] COLORS = {"red", "green", "blue", "black"};

  /** A document with a unique sku, a high-cardinality price, a low-cardinality color, etc. */
  static Document doc(String id, int version, Random rnd) {
    Map<String, Object> f = new LinkedHashMap<>();
    f.put("sku", "sku-" + id + "-" + version);                       // unique per write
    f.put("price", Math.round(rnd.nextDouble() * 100_000) / 100.0);   // ~10^7 distinct values
    f.put("qty", rnd.nextInt(50));                                    // integral numbers
    f.put("color", COLORS[rnd.nextInt(COLORS.length)]);               // dense postings
    if (rnd.nextInt(4) == 0) {
      f.put("tags", List.of("t" + rnd.nextInt(30), "t" + rnd.nextInt(30)));
    }
    if (rnd.nextInt(5) == 0) {
      f.put("score", List.of(rnd.nextInt(10), rnd.nextDouble() * 10, "n/a"));
    }
    if (rnd.nextInt(7) == 0) {
      f.put("qty_text", Integer.toString(rnd.nextInt(50)));          // "42" matches 42
    }
    if (rnd.nextInt(9) == 0) {
      f.put("odd", rnd.nextBoolean() ? -0.0 : 1e300);
    }
    String text = rnd.nextInt(3) == 0 ? null : "item " + id;
    return new Document(id, new float[] {rnd.nextFloat(), rnd.nextFloat()}, text, f);
  }

  static Filter randomFilter(Random rnd, Map<String, Document> live, int depth) {
    int kind = rnd.nextInt(depth > 1 ? 5 : 6);
    switch (kind) {
      case 0 -> {
        // a term that usually exists: pick it from a live document
        Document d = pick(live, rnd);
        String field = new String[] {"sku", "price", "qty", "color", "qty_text", "tags"}[rnd.nextInt(6)];
        Object v = d == null ? "none" : d.fields().get(field);
        if (v instanceof List<?> l && !l.isEmpty()) {
          v = l.get(0);
        }
        if (rnd.nextInt(5) == 0 && v instanceof Number n) {
          v = Integer.toString(n.intValue()); // cross-type: "7" vs 7
        }
        return new Filter.Term(field, v == null ? "missing" : v);
      }
      case 1 -> {
        List<Object> vs = new ArrayList<>();
        for (int i = 0; i < 1 + rnd.nextInt(4); i++) {
          vs.add(rnd.nextBoolean() ? COLORS[rnd.nextInt(4)] : "t" + rnd.nextInt(30));
        }
        return new Filter.Terms(rnd.nextBoolean() ? "color" : "tags", vs);
      }
      case 2 -> {
        String field = new String[] {"price", "qty", "score", "odd", "qty_text", "missing"}[rnd.nextInt(6)];
        double a = rnd.nextDouble() * 1000 - 10;
        double b = a + rnd.nextDouble() * 300;
        Double[] bounds = new Double[4];
        bounds[rnd.nextInt(2)] = rnd.nextInt(6) == 0 ? -0.0 : a;  // gte or gt
        bounds[2 + rnd.nextInt(2)] = b;                          // lte or lt
        if (rnd.nextInt(4) == 0) {
          bounds[rnd.nextInt(4)] = null;                         // half-open
        }
        if (rnd.nextInt(10) == 0) {
          bounds[0] = bounds[1] = 5.0;                           // gte and gt together
        }
        return new Filter.Range(field, bounds[0], bounds[1], bounds[2], bounds[3]);
      }
      case 3 -> {
        return new Filter.Exists(new String[] {"tags", "score", "odd", "text", "vector", "nope"}[rnd.nextInt(6)]);
      }
      default -> {
        List<Filter> must = new ArrayList<>();
        List<Filter> should = new ArrayList<>();
        List<Filter> mustNot = new ArrayList<>();
        for (int i = 0; i < rnd.nextInt(3); i++) {
          must.add(randomFilter(rnd, live, depth + 1));
        }
        for (int i = 0; i < rnd.nextInt(3); i++) {
          should.add(randomFilter(rnd, live, depth + 1));
        }
        for (int i = 0; i < rnd.nextInt(2); i++) {
          mustNot.add(randomFilter(rnd, live, depth + 1));
        }
        return new Filter.Bool(must, should, mustNot);
      }
    }
  }

  static Document pick(Map<String, Document> live, Random rnd) {
    if (live.isEmpty()) {
      return null;
    }
    List<Document> all = new ArrayList<>(live.values());
    return all.get(rnd.nextInt(all.size()));
  }

  static void assertFiltersAgree(SearchIndex idx, Map<String, Document> live, Random rnd, int n,
      String phase) {
    for (int i = 0; i < n; i++) {
      Filter f = randomFilter(rnd, live, 0);
      assertEquals(expected(live, f), idx.matchingIds(f), phase + ": " + f);
    }
  }

  static IndexSettings settings() {
    return new IndexSettings(2, VectorSimilarity.EUCLIDEAN, IndexSettings.IndexType.HNSW, null,
        null, Durability.ASYNC);
  }

  // --- tests ------------------------------------------------------------------------------------

  @Test
  void agreesWithBruteForceThroughUpdatesDeletesFlushMergeAndRestart() throws Exception {
    Random rnd = new Random(42);
    Map<String, Document> live = new HashMap<>();
    Path data = dir.resolve("idx");
    SearchIndex idx = SearchIndex.open("ref", settings(), data);
    int version = 0;
    for (int i = 0; i < 3000; i++) {
      Document d = doc("d" + i, version++, rnd);
      idx.index(d);
      live.put(d.id(), d);
    }
    assertFiltersAgree(idx, live, rnd, 300, "inserts");

    for (int i = 0; i < 1500; i++) {
      String id = "d" + rnd.nextInt(3500);
      if (rnd.nextInt(3) == 0) {
        idx.delete(id);
        live.remove(id);
      } else {
        Document d = doc(id, version++, rnd);
        idx.index(d);
        live.put(id, d);
      }
    }
    assertFiltersAgree(idx, live, rnd, 300, "updates and deletes");

    idx.flush();
    assertFiltersAgree(idx, live, rnd, 100, "flush");
    for (int i = 0; i < 300; i++) { // writes after the snapshot, replayed from the WAL on restart
      Document d = doc("d" + rnd.nextInt(3500), version++, rnd);
      idx.index(d);
      live.put(d.id(), d);
    }
    idx.close();

    idx = SearchIndex.open("ref", settings(), data);
    assertEquals(live.size(), idx.docCount());
    assertFiltersAgree(idx, live, rnd, 300, "restart");

    idx.forceMerge();
    assertFiltersAgree(idx, live, rnd, 300, "force merge");
    idx.close();

    idx = SearchIndex.open("ref", settings(), data);
    assertFiltersAgree(idx, live, rnd, 200, "restart after force merge");
    idx.close();
  }

  @Test
  void agreesWithBruteForceAfterConcurrentBulkAndWriters() throws Exception {
    SearchIndex idx = SearchIndex.inMemory("conc", IndexSettings.hnsw(2, VectorSimilarity.EUCLIDEAN));
    Map<String, Document> latest = new ConcurrentHashMap<>();
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    for (int t = 0; t < threads; t++) {
      int thread = t;
      pool.execute(() -> {
        Random rnd = new Random(100 + thread);
        List<Document> batch = new ArrayList<>();
        for (int i = 0; i < 1500; i++) {
          // each thread owns its ids, so the final state is deterministic per id
          Document d = doc("t" + thread + "-" + rnd.nextInt(800), i, rnd);
          if (rnd.nextInt(10) == 0) {
            idx.delete(d.id());
            latest.remove(d.id());
          } else if (rnd.nextInt(3) == 0) {
            batch.add(d);
            if (batch.size() == 32) {
              idx.bulk(batch.stream().<BulkOp>map(BulkOp.Index::new).toList());
              for (Document b : batch) {
                latest.put(b.id(), b);
              }
              batch.clear();
            }
          } else {
            idx.index(d);
            latest.put(d.id(), d);
          }
        }
        idx.bulk(batch.stream().<BulkOp>map(BulkOp.Index::new).toList());
        for (Document b : batch) {
          latest.put(b.id(), b);
        }
      });
    }
    pool.shutdown();
    assertTrue(pool.awaitTermination(120, TimeUnit.SECONDS));
    Map<String, Document> live = new HashMap<>(latest);
    assertEquals(live.size(), idx.docCount());
    assertFiltersAgree(idx, live, new Random(9), 400, "concurrent");
  }

  @Test
  void highCardinalityValuesUseSingletonPostingsAndReportMetadataMemory() {
    SearchIndex idx = SearchIndex.inMemory("hc", IndexSettings.hnsw(2, VectorSimilarity.EUCLIDEAN));
    int n = 20_000;
    for (int i = 0; i < n; i++) {
      idx.index(new Document("d" + i, new float[] {i, 0}, null,
          Map.of("uid", "u" + i, "color", COLORS[i % 4])));
    }
    @SuppressWarnings("unchecked")
    Map<String, Object> meta = (Map<String, Object>) idx.stats().get("metadata");
    @SuppressWarnings("unchecked")
    Map<String, Object> keyword = (Map<String, Object>) meta.get("keyword");
    assertEquals(2, keyword.get("fields"));
    assertEquals((long) n + 4, keyword.get("values"));
    assertEquals((long) n, keyword.get("single"));
    assertEquals(4L, keyword.get("dense"));
    long bytes = ((Number) meta.get("estimated_bytes")).longValue();
    // ~100 bytes per unique value plus four dense lists; the old layout took ~24 KiB per value.
    assertTrue(bytes < 200L * n, "metadata bytes " + bytes);
    assertEquals(Set.of("d123"), idx.matchingIds(new Filter.Term("uid", "u123")));
    assertEquals(n / 4, idx.matchingIds(new Filter.Term("color", "red")).size());
  }

  @Test
  void nonFiniteMetadataNumbersAreRejectedBecauseStorageCannotKeepThem() {
    SearchIndex idx = SearchIndex.inMemory("nf", IndexSettings.hnsw(2, VectorSimilarity.EUCLIDEAN));
    for (Object bad : List.of(Double.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
        List.of(1, Double.NaN), Map.of("inner", Double.POSITIVE_INFINITY))) {
      Document d = new Document("x", new float[] {1, 0}, null, Map.of("v", bad));
      org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
          () -> idx.index(d), String.valueOf(bad));
      List<String> errors = idx.bulk(List.of(new BulkOp.Index(d)));
      assertTrue(errors.get(0) != null && errors.get(0).contains("non-finite"), errors.toString());
    }
    assertEquals(0, idx.docCount());
  }

  @Test
  void rangeEdgeCasesMatchComparisonSemantics() {
    SearchIndex idx = SearchIndex.inMemory("edge", IndexSettings.hnsw(2, VectorSimilarity.EUCLIDEAN));
    Object[] values = {-0.0, 0.0, 5, 5.0, 5.5, -Double.MAX_VALUE, Double.MAX_VALUE,
        Long.MAX_VALUE, "5", List.of(1, 9), List.of("x", 3.25), 2.5f};
    Map<String, Document> live = new HashMap<>();
    for (int i = 0; i < values.length; i++) {
      Map<String, Object> f = new HashMap<>();
      f.put("v", values[i]);
      Document d = new Document("e" + i, new float[] {i, 0}, null, f);
      idx.index(d);
      live.put(d.id(), d);
    }
    Double[] probes = {null, -0.0, 0.0, 5.0, 5.5, 3.25, 9.0, Double.NEGATIVE_INFINITY,
        Double.POSITIVE_INFINITY, Double.NaN};
    for (Double gte : probes) {
      for (Double gt : probes) {
        for (Double lte : probes) {
          for (Double lt : Arrays.asList(null, 5.0, Double.POSITIVE_INFINITY)) {
            Filter f = new Filter.Range("v", gte, gt, lte, lt);
            assertEquals(expected(live, f), idx.matchingIds(f), f.toString());
          }
        }
      }
    }
  }
}
