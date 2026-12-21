package io.vse.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.TestData;
import io.vse.bench.Datasets;
import io.vse.core.FilterStrategy;
import io.vse.core.ScoredDoc;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorSimilarity;
import io.vse.index.hnsw.HnswConfig;
import io.vse.index.hnsw.HnswIndex;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class HnswIndexTest {

  static final int N = 5_000;
  static final int DIMS = 32;
  static final int K = 10;

  static double meanRecall(HnswIndex idx, float[][] queries, List<List<ScoredDoc>> truth,
                           SearchParams p, BitSet filter) {
    double sum = 0;
    for (int q = 0; q < queries.length; q++) {
      sum += ExactSearch.recall(idx.search(queries[q], K, p, filter).hits(), truth.get(q));
    }
    return sum / queries.length;
  }

  @ParameterizedTest
  @EnumSource(VectorSimilarity.class)
  void recallIsHighForEverySimilarity(VectorSimilarity sim) {
    float[][] all = TestData.clustered(N + 50, DIMS, 11);
    float[][] base = Arrays.copyOfRange(all, 0, N);
    float[][] queries = Arrays.copyOfRange(all, N, N + 50);
    HnswIndex idx = new HnswIndex(DIMS, sim, HnswConfig.of(16, 100));
    for (int i = 0; i < N; i++) {
      idx.add(i, base[i]);
    }
    List<List<ScoredDoc>> truth = Datasets.groundTruth(base, queries, K, sim);
    double recall = meanRecall(idx, queries, truth, SearchParams.defaults(K).withNumCandidates(100), null);
    assertTrue(recall > 0.95, sim + " recall too low: " + recall);
  }

  @Test
  void concurrentBuildProducesAConnectedHighRecallGraph() throws Exception {
    float[][] all = TestData.clustered(N + 50, DIMS, 12);
    float[][] base = Arrays.copyOfRange(all, 0, N);
    float[][] queries = Arrays.copyOfRange(all, N, N + 50);
    HnswIndex idx = new HnswIndex(DIMS, VectorSimilarity.COSINE, HnswConfig.of(16, 100));
    ExecutorService pool = Executors.newFixedThreadPool(8);
    for (int t = 0; t < 8; t++) {
      int offset = t;
      pool.submit(() -> {
        for (int i = offset; i < N; i += 8) {
          idx.add(i, base[i]);
          if (i % 97 == 0) { // interleave searches with writes
            idx.search(base[i], 5, SearchParams.defaults(5), null);
          }
        }
      });
    }
    pool.shutdown();
    assertTrue(pool.awaitTermination(2, TimeUnit.MINUTES));
    assertEquals(N, idx.size());
    assertTrue(idx.connectivity() > 0.999, "connectivity " + idx.connectivity());
    List<List<ScoredDoc>> truth = Datasets.groundTruth(base, queries, K, VectorSimilarity.COSINE);
    double recall = meanRecall(idx, queries, truth, SearchParams.defaults(K).withNumCandidates(100), null);
    assertTrue(recall > 0.95, "recall " + recall);
  }

  /**
   * Regression test: under heavy contention a node could receive back links from concurrent
   * inserts before appending its own forward links, overflowing its list (found by EsCompare's
   * parallel build, crashed with ArrayIndexOutOfBoundsException in NeighborArray.copyTo).
   */
  @Test
  void neighbourListsNeverExceedTheirCapUnderHighContention() throws Exception {
    for (int round = 0; round < 3; round++) {
      float[][] base = TestData.clustered(20_000, 8, 100 + round);
      HnswIndex idx = new HnswIndex(8, VectorSimilarity.EUCLIDEAN, HnswConfig.of(4, 16));
      ExecutorService pool = Executors.newFixedThreadPool(16);
      List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
      for (int t = 0; t < 16; t++) {
        int offset = t;
        futures.add(pool.submit(() -> {
          for (int i = offset; i < base.length; i += 16) {
            idx.add(i, base[i]);
          }
        }));
      }
      for (var f : futures) {
        f.get(); // rethrows any exception from the insert threads
      }
      pool.shutdown();
      assertEquals(base.length, idx.size());
      assertTrue(idx.maxDegreeRatio() <= 1.0, "degree cap exceeded: " + idx.maxDegreeRatio());
    }
  }

  @Test
  void largerEfNeverHurtsRecallMuch() {
    float[][] all = TestData.clustered(N + 50, DIMS, 13);
    float[][] base = Arrays.copyOfRange(all, 0, N);
    float[][] queries = Arrays.copyOfRange(all, N, N + 50);
    HnswIndex idx = new HnswIndex(DIMS, VectorSimilarity.EUCLIDEAN, HnswConfig.of(8, 40));
    IntStream.range(0, N).parallel().forEach(i -> idx.add(i, base[i]));
    List<List<ScoredDoc>> truth = Datasets.groundTruth(base, queries, K, VectorSimilarity.EUCLIDEAN);
    double low = meanRecall(idx, queries, truth, SearchParams.defaults(K).withNumCandidates(10), null);
    double high = meanRecall(idx, queries, truth, SearchParams.defaults(K).withNumCandidates(300), null);
    assertTrue(high >= low - 0.01, "ef=300 " + high + " vs ef=10 " + low);
    assertTrue(high > 0.97, "ef=300 recall " + high);
  }

  @ParameterizedTest
  @EnumSource(FilterStrategy.class)
  void filteredSearchOnlyReturnsMatchingDocsWithGoodRecall(FilterStrategy strategy) {
    float[][] all = TestData.clustered(N + 30, DIMS, 14);
    float[][] base = Arrays.copyOfRange(all, 0, N);
    float[][] queries = Arrays.copyOfRange(all, N, N + 30);
    HnswIndex idx = new HnswIndex(DIMS, VectorSimilarity.COSINE, HnswConfig.of(16, 100));
    IntStream.range(0, N).parallel().forEach(i -> idx.add(i, base[i]));
    for (double selectivity : new double[] {0.5, 0.1, 0.005}) {
      BitSet filter = new BitSet(N);
      int stride = (int) Math.round(1 / selectivity);
      for (int i = 0; i < N; i += stride) {
        filter.set(i);
      }
      double recall = 0;
      for (float[] q : queries) {
        TopDocs td = idx.search(q, K, SearchParams.defaults(K).withNumCandidates(100)
            .withFilterStrategy(strategy), filter);
        for (ScoredDoc d : td.hits()) {
          assertTrue(filter.get(d.ord()), "returned doc outside the filter: " + td.strategy());
        }
        List<ScoredDoc> truth = ExactSearch.search(VectorSimilarity.COSINE.prepare(q), K, N,
            idx::vector, VectorSimilarity.COSINE, filter, "exact").hits();
        recall += ExactSearch.recall(td.hits(), truth);
      }
      recall /= queries.length;
      // Forced pure-graph strategies are allowed to degrade at extreme selectivity (the predicate
      // subgraph fragments); that is exactly the case AUTO routes to exact search instead.
      boolean pureGraph = strategy == FilterStrategy.FILTERED_TRAVERSAL
          || strategy == FilterStrategy.TWO_HOP;
      double min = selectivity < 0.01 && pureGraph ? 0.0 : 0.9;
      assertTrue(recall >= min, strategy + " @ " + selectivity + " recall " + recall);
    }
  }

  @Test
  void autoPlannerScansSmallFiltersAndTraversesLargeOnes() {
    HnswIndex idx = new HnswIndex(4, VectorSimilarity.COSINE, HnswConfig.DEFAULT); // m=16, ratio 4
    int ef = 100; // exact budget = 4 * 100 * 16 = 6,400 matches
    // the review's case: 20% of a 5k index is 1,000 documents, cheaper to scan than to traverse
    assertEquals(FilterStrategy.EXACT, idx.plan(FilterStrategy.AUTO, 1_000, 5_000, ef));
    assertEquals(FilterStrategy.EXACT, idx.plan(FilterStrategy.AUTO, 4_000, 20_000, ef));
    assertEquals(FilterStrategy.EXACT, idx.plan(FilterStrategy.AUTO, 5_000, 100_000, ef));
    // the same 20% of 100k is 20,000 documents: the graph wins; below 30% two-hop is used
    assertEquals(FilterStrategy.TWO_HOP, idx.plan(FilterStrategy.AUTO, 20_000, 100_000, ef));
    assertEquals(FilterStrategy.FILTERED_TRAVERSAL, idx.plan(FilterStrategy.AUTO, 50_000, 100_000, ef));
    assertEquals(FilterStrategy.FILTERED_TRAVERSAL, idx.plan(FilterStrategy.AUTO, 10_000, 20_000, ef));
    // tiny selectivity is exact regardless of the budget; forced strategies are never re-planned
    assertEquals(FilterStrategy.EXACT, idx.plan(FilterStrategy.AUTO, 9_000, 1_000_000, ef));
    assertEquals(FilterStrategy.TWO_HOP, idx.plan(FilterStrategy.TWO_HOP, 10, 5_000, ef));
    // ratio 0 restores the purely selectivity-based planner
    HnswIndex legacy = new HnswIndex(4, VectorSimilarity.COSINE,
        new HnswConfig(16, 100, 0.01, 0.30, 0));
    assertEquals(FilterStrategy.TWO_HOP, legacy.plan(FilterStrategy.AUTO, 1_000, 5_000, ef));

    // and end to end: a 20% filter on a small index runs as an exact scan
    float[] v = {1, 2, 3, 4};
    for (int i = 0; i < 2_000; i++) {
      v[i % 4] += 0.01f;
      idx.add(i, v);
    }
    BitSet mid = new BitSet();
    mid.set(0, 400);
    assertTrue(idx.search(v, 5, SearchParams.defaults(5), mid).strategy().startsWith("exact"));
  }

  @Test
  void rejectsWrongDimensionsAndDuplicateOrdinals() {
    HnswIndex idx = new HnswIndex(3, VectorSimilarity.EUCLIDEAN, HnswConfig.DEFAULT);
    idx.add(0, new float[] {1, 2, 3});
    assertThrows(IllegalArgumentException.class, () -> idx.add(1, new float[] {1, 2}));
    assertThrows(IllegalArgumentException.class, () -> idx.add(0, new float[] {1, 2, 3}));
    assertEquals(0, idx.search(new float[] {1, 2, 3}, 1, SearchParams.defaults(1), null).hits().get(0).ord());
  }

  @Test
  void emptyIndexReturnsNoHits() {
    HnswIndex idx = new HnswIndex(3, VectorSimilarity.EUCLIDEAN, HnswConfig.DEFAULT);
    assertTrue(idx.search(new float[] {1, 2, 3}, 5, SearchParams.defaults(5), null).hits().isEmpty());
  }

  @Test
  void autoFallsBackToAScanWhenTheTraversalStrandsShortOfK() {
    // Two far-apart clusters; the filter only passes points in the cluster the query is NOT in,
    // so a filtered traversal that starts near the query finds nothing that passes.
    java.util.Random rnd = new java.util.Random(5);
    HnswIndex idx = new HnswIndex(8, VectorSimilarity.EUCLIDEAN, HnswConfig.of(8, 40));
    BitSet farSide = new BitSet();
    for (int i = 0; i < 4_000; i++) {
      float[] v = new float[8];
      for (int d = 0; d < 8; d++) {
        v[d] = (float) rnd.nextGaussian();
      }
      v[0] += i % 2 == 0 ? 50 : -50;
      idx.add(i, v);
      if (i % 2 == 1 && i % 5 < 4) {
        farSide.set(i); // 40% of the far cluster: 20% of all points, so AUTO plans two-hop
      }
    }
    float[] q = new float[8];
    q[0] = 50;
    SearchParams p = SearchParams.defaults(10);
    TopDocs auto = idx.search(q, 10, p, farSide);
    assertEquals(10, auto.hits().size(), auto.strategy());
    assertTrue(auto.strategy().endsWith("->exact"), auto.strategy());
    auto.hits().forEach(h -> assertTrue(farSide.get(h.ord())));

    // Forced strategies keep their raw behaviour: that is what the comparison views show.
    TopDocs forced = idx.search(q, 10, p.withFilterStrategy(FilterStrategy.TWO_HOP), farSide);
    assertTrue(forced.hits().size() <= 10);
    assertTrue(forced.strategy().equals("hnsw(two_hop)"), forced.strategy());
  }

  @Test
  void searchTraceReportsEveryScoredNode() {
    float[][] all = TestData.clustered(2_050, DIMS, 21);
    HnswIndex idx = new HnswIndex(DIMS, VectorSimilarity.COSINE, HnswConfig.DEFAULT);
    for (int i = 0; i < 2_000; i++) {
      idx.add(i, all[i]);
    }
    int[] scored = new int[1];
    java.util.Set<Integer> seen = new java.util.HashSet<>();
    TopDocs td = idx.search(all[2_010], 10, SearchParams.defaults(10), null, (node, layer, wasScored) -> {
      if (wasScored) {
        scored[0]++;
      }
      seen.add(node);
      assertTrue(layer >= 0 && layer <= idx.level(node));
    });
    assertEquals(td.visited(), scored[0]);
    td.hits().forEach(h -> assertTrue(seen.contains(h.ord())));
    for (int layer = 0; layer <= idx.level(0); layer++) {
      for (int nb : idx.neighbors(0, layer)) {
        assertTrue(idx.level(nb) >= layer);
      }
    }
  }

  @Test
  void cosinePlannerAdaptsWithoutChangingForcedStrategies() {
    for (float spread : new float[] {0.5f, 1.5f, 10f}) {
      float[][] data = Datasets.gaussianMixture(2049, 64, 10, spread, 42);
      HnswIndex index = new HnswIndex(64, VectorSimilarity.COSINE, HnswConfig.DEFAULT,
          new java.util.Random(42)::nextDouble);
      for (int i = 0; i < 2048; i++) {
        index.add(i, data[i]);
      }
      FilterStrategy mid = spread == 0.5f ? FilterStrategy.TWO_HOP : FilterStrategy.EXACT;
      assertEquals(mid, index.plan(FilterStrategy.AUTO, 4000, 20000, 100));
      assertEquals(mid, index.plan(FilterStrategy.AUTO, 5000, 100000, 100));
      assertEquals(FilterStrategy.EXACT, index.plan(FilterStrategy.AUTO, 1000, 20000, 100));
      assertEquals(FilterStrategy.FILTERED_TRAVERSAL,
          index.plan(FilterStrategy.FILTERED_TRAVERSAL, 50000, 100000, 100));
      if (spread == 0.5f) {
        // Outside the query cluster, a short walk must not return weak candidates unchecked.
        BitSet away = new BitSet();
        float[] query = VectorSimilarity.COSINE.prepare(data[2048]);
        for (int i = 0; away.cardinality() < 500 && i < 2048; i++) {
          if (VectorSimilarity.COSINE.compare(query, index.vector(i)) < 0.75f) {
            away.set(i);
          }
        }
        SearchParams params = SearchParams.defaults(3).withNumCandidates(10);
        TopDocs result = index.search(data[2048], 3, params, away);
        assertTrue(result.strategy().endsWith("->exact"), result.strategy());
        assertEquals(index.search(data[2048], 3, params.withFilterStrategy(FilterStrategy.EXACT),
            away).hits(), result.hits());
      }
      if (spread == 10f) {
        assertEquals(FilterStrategy.EXACT, index.plan(FilterStrategy.AUTO, 20000, 100000, 100));
        assertEquals(FilterStrategy.EXACT, index.plan(FilterStrategy.AUTO, 50000, 100000, 100));
        assertEquals(FilterStrategy.FILTERED_TRAVERSAL,
            index.plan(FilterStrategy.AUTO, 80000, 100000, 100));
        BitSet filter = new BitSet();
        filter.set(0, 1200);
        SearchParams params = SearchParams.defaults(10).withNumCandidates(10);
        TopDocs result = index.search(data[2048], 10, params, filter);
        assertTrue(result.strategy().startsWith("exact"));
        assertEquals(index.search(data[2048], 10, params.withFilterStrategy(FilterStrategy.EXACT),
            filter).hits(), result.hits());
        // At ef=2 the diffuse scan budget is 1,280. A larger filter should use all four seeds.
        filter.set(1200, 2048);
        BitSet seeds = new BitSet();
        TopDocs expanded = index.search(data[2048], 2, params.withNumCandidates(2), filter,
            (ord, level, scored) -> {
              if (level == 0 && scored) {
                seeds.set(ord);
              }
            });
        assertEquals(2, expanded.hits().size());
        for (int i = 0; i < 2048; i += 512) {
          assertTrue(seeds.get(i), "missing layer-zero entry " + i);
        }
      }
    }
  }
}
