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
}
