package io.vse.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.TestData;
import io.vse.core.SearchParams;
import io.vse.core.VectorSimilarity;
import io.vse.search.Filter;
import io.vse.search.KnnQuery;
import io.vse.search.SearchRequest;
import io.vse.search.SearchRequest.Fusion;
import io.vse.search.SearchResponse;
import io.vse.storage.Durability;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class SearchIndexTest {

  @TempDir
  Path dir;

  static final String[] CATEGORIES = {"shoes", "shirts", "hats", "bags"};

  static Document product(int i, float[] v) {
    return new Document("p" + i, v, "product " + i + " " + CATEGORIES[i % 4] + (i % 10 == 0 ? " waterproof" : ""),
        Map.of("category", CATEGORIES[i % 4], "price", i % 100, "in_stock", i % 3 != 0));
  }

  static SearchRequest knn(float[] v, int k, Filter f) {
    return new SearchRequest(new KnnQuery(v, k, SearchParams.defaults(k).withNumCandidates(100)),
        null, f, k, null, true);
  }

  @ParameterizedTest
  @EnumSource(IndexSettings.IndexType.class)
  void indexSearchFilterAcrossIndexTypes(IndexSettings.IndexType type) {
    IndexSettings settings = new IndexSettings(16, VectorSimilarity.COSINE, type, null,
        io.vse.index.ivf.IvfConfig.of(16, 8, io.vse.index.ivf.IvfConfig.Quantization.INT8, 2), null);
    SearchIndex idx = SearchIndex.inMemory("products", settings);
    float[][] vectors = TestData.clustered(2_000, 16, 21);
    for (int i = 0; i < vectors.length; i++) {
      idx.index(product(i, vectors[i]));
    }
    SearchResponse r = idx.search(knn(vectors[8], 5, null));
    assertEquals("p8", r.hits().get(0).id());
    assertEquals("shoes", r.hits().get(0).source().get("category"));

    Filter shirtsUnder50 = new Filter.Bool(
        List.of(new Filter.Term("category", "shirts"), new Filter.Range("price", null, null, null, 50.0)),
        null, List.of(new Filter.Term("in_stock", false)));
    r = idx.search(knn(vectors[8], 10, shirtsUnder50));
    assertEquals(10, r.hits().size());
    for (SearchResponse.Hit h : r.hits()) {
      assertEquals("shirts", h.source().get("category"));
      assertTrue(((Number) h.source().get("price")).intValue() < 50);
      assertEquals(true, h.source().get("in_stock"));
    }
  }

  @Test
  void updatesAndDeletesAreVisibleImmediately() {
    SearchIndex idx = SearchIndex.inMemory("t", IndexSettings.hnsw(2, VectorSimilarity.EUCLIDEAN));
    idx.index(new Document("a", new float[] {0, 0}, null, Map.of("v", 1)));
    idx.index(new Document("b", new float[] {10, 10}, null, Map.of("v", 1)));
    idx.index(new Document("a", new float[] {10, 9}, null, Map.of("v", 2))); // update moves "a"
    SearchResponse r = idx.search(knn(new float[] {0, 0}, 2, null));
    assertEquals(2, r.hits().size());
    assertEquals(2, idx.docCount());
    assertEquals(2, ((Number) idx.get("a").fields().get("v")).intValue());

    assertTrue(idx.delete("b"));
    assertFalse(idx.delete("b"));
    r = idx.search(knn(new float[] {10, 10}, 5, null));
    assertEquals(List.of("a"), r.hits().stream().map(SearchResponse.Hit::id).toList());
    assertNull(idx.get("b"));
    // old version of "a" must not match a filter on its old value
    r = idx.search(knn(new float[] {0, 0}, 5, new Filter.Term("v", 1)));
    assertTrue(r.hits().isEmpty());
  }

  @Test
  void hybridSearchFusesKnnAndBm25() {
    SearchIndex idx = SearchIndex.inMemory("h", IndexSettings.hnsw(16, VectorSimilarity.COSINE));
    float[][] vectors = TestData.clustered(500, 16, 22);
    for (int i = 0; i < vectors.length; i++) {
      idx.index(product(i, vectors[i]));
    }
    SearchResponse textOnly = idx.search(new SearchRequest(null, "waterproof", null, 10, null, true));
    assertEquals(10, textOnly.hits().size());
    textOnly.hits().forEach(h -> assertTrue(((String) h.source().get("text")).contains("waterproof")));

    SearchRequest hybrid = new SearchRequest(
        new KnnQuery(vectors[20], 20, SearchParams.defaults(20)), "waterproof", null, 5,
        new Fusion.Rrf(60, 100), true);
    SearchResponse r = idx.search(hybrid);
    assertEquals("p20", r.hits().get(0).id(), "nearest AND waterproof ranks first");
    assertNotNull(r.profile().fusion());
    assertTrue(r.profile().knnHits() > 0 && r.profile().textHits() > 0);

    SearchResponse linear = idx.search(new SearchRequest(
        new KnnQuery(vectors[20], 20, SearchParams.defaults(20)), "waterproof", null, 5,
        new Fusion.Linear(0.5f, 0.5f, 100), true));
    assertEquals("p20", linear.hits().get(0).id());
  }

  @Test
  void concurrentWritersAndReaders() throws Exception {
    SearchIndex idx = SearchIndex.inMemory("c", IndexSettings.hnsw(8, VectorSimilarity.COSINE));
    float[][] vectors = TestData.clustered(4_000, 8, 23);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    List<Throwable> errors = new java.util.concurrent.CopyOnWriteArrayList<>();
    for (int t = 0; t < 6; t++) {
      int offset = t;
      pool.submit(() -> {
        try {
          for (int i = offset; i < vectors.length; i += 6) {
            idx.index(product(i, vectors[i]));
            if (i % 50 == 0) {
              idx.delete("p" + (i / 2));
            }
          }
        } catch (Throwable e) {
          errors.add(e);
        }
      });
    }
    for (int t = 0; t < 2; t++) {
      pool.submit(() -> {
        Random r = new Random();
        try {
          for (int i = 0; i < 300; i++) {
            idx.search(knn(vectors[r.nextInt(vectors.length)], 5, new Filter.Term("category", "hats")));
          }
        } catch (Throwable e) {
          errors.add(e);
        }
      });
    }
    pool.shutdown();
    assertTrue(pool.awaitTermination(2, TimeUnit.MINUTES));
    assertTrue(errors.isEmpty(), errors.toString());
    assertTrue(idx.docCount() > 3_900);
  }

  @Test
  void bulkReportsPerItemErrors() {
    SearchIndex idx = SearchIndex.inMemory("b", IndexSettings.hnsw(2, VectorSimilarity.EUCLIDEAN));
    List<BulkOp> ops = new ArrayList<>();
    ops.add(new BulkOp.Index(new Document("ok", new float[] {1, 1}, null, null)));
    ops.add(new BulkOp.Index(new Document("bad-dims", new float[] {1, 1, 1}, null, null)));
    ops.add(new BulkOp.Index(new Document("ok", new float[] {2, 2}, null, null))); // same id -> sequential
    ops.add(new BulkOp.Delete("missing"));
    List<String> errors = idx.bulk(ops);
    assertNull(errors.get(0));
    assertTrue(errors.get(1).contains("3 dims"));
    assertNull(errors.get(2));
    assertEquals(1, idx.docCount());
    assertEquals(2f, idx.get("ok").vector()[0]);
  }

  @Test
  void recoversFromWalAfterCrashAndFromSnapshotAfterFlush() throws Exception {
    IndexSettings settings = new IndexSettings(4, VectorSimilarity.EUCLIDEAN, IndexSettings.IndexType.HNSW,
        null, null, Durability.REQUEST);
    Path d = dir.resolve("idx");
    SearchIndex idx = SearchIndex.open("r", settings, d);
    for (int i = 0; i < 200; i++) {
      idx.index(new Document("d" + i, new float[] {i, 0, 0, 0}, "doc " + i, Map.of("i", i)));
    }
    idx.delete("d5");
    // "crash": drop the instance without flush (the WAL is fsynced per request)
    idx.close();

    SearchIndex recovered = SearchIndex.open("r", SearchIndex.readSettings(d), d);
    assertEquals(199, recovered.docCount());
    assertNull(recovered.get("d5"));
    assertEquals("d42", recovered.search(knn(new float[] {42, 0, 0, 0}, 1, null)).hits().get(0).id());

    recovered.flush(); // snapshot + truncate WAL
    recovered.index(new Document("after-flush", new float[] {1000, 0, 0, 0}, null, null));
    recovered.close();

    SearchIndex again = SearchIndex.open("r", SearchIndex.readSettings(d), d);
    assertEquals(200, again.docCount());
    assertNotNull(again.get("after-flush"));
    assertEquals("doc 7", again.get("d7").text());
    again.close();
  }

  @Test
  void forceMergeExpungesDeletes() throws Exception {
    SearchIndex idx = SearchIndex.inMemory("m", IndexSettings.hnsw(4, VectorSimilarity.EUCLIDEAN));
    IntStream.range(0, 1_000).forEach(i -> idx.index(new Document("d" + i, new float[] {i, 1, 2, 3}, null, null)));
    IntStream.range(0, 1_000).filter(i -> i % 2 == 0).forEach(i -> idx.delete("d" + i));
    assertEquals(500, ((Map<?, ?>) idx.stats().get("docs")).get("deleted"));
    idx.forceMerge();
    Map<?, ?> docs = (Map<?, ?>) idx.stats().get("docs");
    assertEquals(0, docs.get("deleted"));
    assertEquals(500, docs.get("max_ord"));
    assertEquals("d11", idx.search(knn(new float[] {10.6f, 1, 2, 3}, 1, null)).hits().get(0).id());
  }

  @Test
  void rejectsInvalidDocuments() {
    SearchIndex idx = SearchIndex.inMemory("v", IndexSettings.hnsw(2, VectorSimilarity.COSINE));
    assertThrows(IllegalArgumentException.class, () -> idx.index(new Document("x", new float[] {0, 0}, null, null)));
    assertThrows(IllegalArgumentException.class, () -> idx.index(new Document("x", null, null, null)));
    assertThrows(IllegalArgumentException.class, () -> idx.index(new Document("", new float[] {1, 0}, null, null)));
  }

  @Test
  void engineManagesIndicesAndReloadsThemOnRestart() throws Exception {
    try (SearchEngine engine = new SearchEngine(dir, 1 << 20)) {
      engine.create("one", IndexSettings.hnsw(2, VectorSimilarity.EUCLIDEAN));
      engine.get("one").index(new Document("a", new float[] {1, 2}, null, null));
      assertThrows(SearchEngine.IndexAlreadyExistsException.class,
          () -> engine.create("one", IndexSettings.hnsw(2, VectorSimilarity.EUCLIDEAN)));
      assertThrows(IllegalArgumentException.class,
          () -> engine.create("Bad Name", IndexSettings.hnsw(2, VectorSimilarity.EUCLIDEAN)));
      engine.create("two", IndexSettings.hnsw(2, VectorSimilarity.EUCLIDEAN));
      engine.delete("two");
    }
    try (SearchEngine engine = new SearchEngine(dir, 1 << 20)) {
      assertEquals(List.of("one"), engine.snapshot().keySet().stream().toList());
      assertNotNull(engine.get("one").get("a"));
      assertThrows(SearchEngine.IndexNotFoundException.class, () -> engine.get("two"));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // v0.2 regressions
  // ---------------------------------------------------------------------------------------------

  /**
   * Many threads race index and delete operations on a handful of ids. Whatever order the threads
   * finish in, the live state must equal what replaying the write-ahead log produces. Before
   * writes carried sequence numbers, the in-memory winner and the log's last record for an id
   * could disagree, so a restart changed documents.
   */
  @Test
  void concurrentWritesToOneIdRecoverToTheVisibleState() throws Exception {
    IndexSettings settings = new IndexSettings(4, VectorSimilarity.EUCLIDEAN,
        IndexSettings.IndexType.FLAT, null, null, Durability.ASYNC);
    Path idxDir = dir.resolve("race");
    int ids = 8;
    // the version travels in the text: a unique keyword value per write would allocate a bitset
    // page per value
    Map<String, Object> visible = new java.util.HashMap<>();
    try (SearchIndex idx = SearchIndex.open("race", settings, idxDir)) {
      ExecutorService pool = Executors.newFixedThreadPool(16);
      java.util.concurrent.atomic.AtomicInteger version = new java.util.concurrent.atomic.AtomicInteger();
      List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
      for (int t = 0; t < 16; t++) {
        int seed = t;
        fs.add(pool.submit(() -> {
          Random rnd = new Random(seed);
          for (int op = 0; op < 3_000; op++) {
            String id = "d" + rnd.nextInt(ids);
            int roll = rnd.nextInt(10);
            if (roll == 0) {
              idx.delete(id);
            } else if (roll == 1) {
              int v1 = version.incrementAndGet();
              int v2 = version.incrementAndGet();
              idx.bulk(List.of(
                  new BulkOp.Index(new Document(id, new float[] {v1, 0, 0, 1}, "v" + v1, Map.of())),
                  new BulkOp.Index(new Document(id, new float[] {v2, 0, 0, 1}, "v" + v2, Map.of()))));
            } else {
              int v = version.incrementAndGet();
              idx.index(new Document(id, new float[] {v, 0, 0, 1}, "v" + v, Map.of()));
            }
          }
        }));
      }
      for (var f : fs) {
        f.get();
      }
      pool.shutdown();
      for (int i = 0; i < ids; i++) {
        Document d = idx.get("d" + i);
        visible.put("d" + i, d == null ? "deleted" : d.text());
      }
      assertEquals(visible.values().stream().filter(v -> !"deleted".equals(v)).count(),
          (long) idx.docCount());
    }
    try (SearchIndex reopened = SearchIndex.open("race", settings, idxDir)) {
      for (int i = 0; i < ids; i++) {
        Document d = reopened.get("d" + i);
        Object v = d == null ? "deleted" : d.text();
        assertEquals(String.valueOf(visible.get("d" + i)), String.valueOf(v),
            "d" + i + " recovered differently from what readers saw");
      }
    }
  }

  /**
   * The race, made deterministic: writer A logs its update, then stalls before applying it;
   * writer B logs and applies a later update (or a delete) to the same id; A resumes. The log says
   * B came last, so after a restart B's outcome is what recovery rebuilds. Readers must see the
   * same thing before the restart. Without sequence numbers, A's late apply overwrote B in memory.
   */
  @Test
  void aStalledEarlierWriteCannotOverwriteALaterOne() throws Exception {
    for (boolean laterIsDelete : new boolean[] {false, true}) {
      IndexSettings settings = new IndexSettings(2, VectorSimilarity.EUCLIDEAN,
          IndexSettings.IndexType.FLAT, null, null, Durability.REQUEST);
      Path idxDir = dir.resolve("stall-" + laterIsDelete);
      java.util.concurrent.CountDownLatch aLogged = new java.util.concurrent.CountDownLatch(1);
      java.util.concurrent.CountDownLatch bDone = new java.util.concurrent.CountDownLatch(1);
      try (SearchIndex idx = SearchIndex.open("stall", settings, idxDir)) {
        idx.index(new Document("x", new float[] {0, 1}, "original", Map.of()));
        SearchIndex.afterLogHook = () -> {
          if (Thread.currentThread().getName().equals("writer-A")) {
            aLogged.countDown();
            try {
              bDone.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        };
        Thread a = new Thread(() -> idx.index(new Document("x", new float[] {1, 1}, "A", Map.of())),
            "writer-A");
        a.start();
        assertTrue(aLogged.await(10, TimeUnit.SECONDS));
        if (laterIsDelete) {
          assertTrue(idx.delete("x"));
        } else {
          idx.index(new Document("x", new float[] {2, 1}, "B", Map.of()));
        }
        bDone.countDown();
        a.join();
        SearchIndex.afterLogHook = null;

        Document seen = idx.get("x");
        assertEquals(laterIsDelete ? null : "B", seen == null ? null : seen.text());
        assertEquals(laterIsDelete ? 0 : 1, idx.docCount());
      } finally {
        SearchIndex.afterLogHook = null;
      }
      try (SearchIndex reopened = SearchIndex.open("stall", settings, idxDir)) {
        Document recovered = reopened.get("x");
        assertEquals(laterIsDelete ? null : "B", recovered == null ? null : recovered.text());
      }
    }
  }

  @Test
  void aWriteWithAnOlderSequenceNumberNeverWins() {
    IndexSettings settings = new IndexSettings(2, VectorSimilarity.EUCLIDEAN,
        IndexSettings.IndexType.FLAT, null, null, null);
    SearchIndex idx = SearchIndex.inMemory("seq", settings);
    // a bulk that touches one id repeatedly ends with its last operation, though it runs in parallel
    List<BulkOp> ops = new ArrayList<>();
    for (int v = 0; v < 200; v++) {
      ops.add(new BulkOp.Index(new Document("x", new float[] {v, 1}, null, Map.of("v", v))));
    }
    ops.add(new BulkOp.Delete("y"));
    ops.add(new BulkOp.Index(new Document("y", new float[] {1, 1}, null, Map.of("v", "after-delete"))));
    idx.bulk(ops);
    assertEquals(199, ((Number) idx.get("x").fields().get("v")).intValue());
    assertEquals("after-delete", idx.get("y").fields().get("v"));
    assertEquals(2, idx.docCount());
  }

  /** Deleted and replaced documents must not count in BM25's document frequency or length. */
  @Test
  void bm25StatisticsIgnoreDeletedAndReplacedDocuments() {
    IndexSettings settings = new IndexSettings(2, VectorSimilarity.EUCLIDEAN,
        IndexSettings.IndexType.FLAT, null, null, null);
    SearchIndex churned = SearchIndex.inMemory("churned", settings);
    SearchIndex clean = SearchIndex.inMemory("clean", settings);
    for (int i = 0; i < 50; i++) {
      // noise that will be deleted: inflates df("boot") and the average length
      churned.index(new Document("n" + i, null, "boot boot boot noise words here " + i, Map.of()));
    }
    for (int i = 0; i < 50; i++) {
      churned.delete("n" + i);
    }
    for (int i = 0; i < 20; i++) {
      String text = (i % 4 == 0 ? "leather boot " : "canvas shoe ") + "item " + i;
      churned.index(new Document("d" + i, null, "old version " + i, Map.of()));
      churned.index(new Document("d" + i, null, text, Map.of())); // update replaces it
      clean.index(new Document("d" + i, null, text, Map.of()));
    }
    SearchRequest q = new SearchRequest(null, "leather boot", null, 10, null, false);
    List<SearchResponse.Hit> a = churned.search(q).hits();
    List<SearchResponse.Hit> b = clean.search(q).hits();
    assertEquals(b.size(), a.size());
    for (int i = 0; i < a.size(); i++) {
      assertEquals(b.get(i).id(), a.get(i).id());
      assertEquals(b.get(i).score(), a.get(i).score(), 1e-5);
    }
  }

  @Test
  void totalHitsCountsMatchesNotReturnedHits() {
    IndexSettings settings = new IndexSettings(16, VectorSimilarity.COSINE,
        IndexSettings.IndexType.HNSW, null, null, null);
    SearchIndex idx = SearchIndex.inMemory("totals", settings);
    float[][] vectors = TestData.clustered(400, 16, 5);
    for (int i = 0; i < vectors.length; i++) {
      idx.index(product(i, vectors[i])); // every 10th title contains "waterproof"
    }
    idx.delete("p10");
    SearchResponse text = idx.search(new SearchRequest(null, "waterproof", null, 3, null, false));
    assertEquals(3, text.hits().size());
    assertEquals(39, text.totalHits());

    SearchResponse filtered = idx.search(new SearchRequest(null, "waterproof",
        new Filter.Term("category", "shoes"), 3, null, false));
    assertEquals(20, filtered.totalHits()); // waterproof shoes: p0, p20, ... p380

    SearchResponse vector = idx.search(new SearchRequest(new KnnQuery(vectors[3], 10,
        SearchParams.defaults(10)), null, null, 4, null, false));
    assertEquals(4, vector.hits().size());
    assertEquals(10, vector.totalHits());

    SearchResponse hybrid = idx.search(new SearchRequest(new KnnQuery(vectors[3], 10,
        SearchParams.defaults(10)), "waterproof", null, 5, null, false));
    assertTrue(hybrid.totalHits() >= 39 && hybrid.totalHits() <= 49, "" + hybrid.totalHits());
  }
}
