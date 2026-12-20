package io.vse.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.TestData;
import io.vse.bench.Datasets;
import io.vse.core.ScoredDoc;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorSimilarity;
import io.vse.index.ivf.IvfConfig;
import io.vse.index.ivf.IvfConfig.Quantization;
import io.vse.index.ivf.IvfIndex;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class IvfAndFlatIndexTest {

  static final int N = 8_000;
  static final int DIMS = 32;
  static final int K = 10;

  @Test
  void flatIndexIsExact() {
    float[][] all = TestData.clustered(N + 20, DIMS, 1);
    FlatIndex flat = new FlatIndex(DIMS, VectorSimilarity.DOT_PRODUCT);
    for (int i = 0; i < N; i++) {
      flat.add(i, all[i]);
    }
    for (int q = N; q < N + 20; q++) {
      List<ScoredDoc> truth = ExactSearch.groundTruth(Arrays.copyOfRange(all, 0, N), all[q], K,
          VectorSimilarity.DOT_PRODUCT);
      assertEquals(truth, flat.search(all[q], K, SearchParams.defaults(K), null).hits());
    }
  }

  @Test
  void parallelExactSearchMatchesSequential() {
    float[][] base = TestData.clustered(ExactSearch.PARALLEL_THRESHOLD + 5_000, 8, 2);
    FlatIndex flat = new FlatIndex(8, VectorSimilarity.EUCLIDEAN);
    for (int i = 0; i < base.length; i++) {
      flat.add(i, base[i]);
    }
    TopDocs td = flat.search(base[123], 20, SearchParams.defaults(20), null);
    assertTrue(td.strategy().contains("parallel"));
    assertEquals(123, td.hits().get(0).ord());
    assertEquals(ExactSearch.groundTruth(base, base[123], 20, VectorSimilarity.EUCLIDEAN), td.hits());
  }

  @ParameterizedTest
  @CsvSource({"NONE,0,0.93", "INT8,0,0.92", "PQ,8,0.85", "PQ,16,0.90"})
  void ivfRecallPerQuantization(Quantization quant, int pqM, double minRecall) {
    float[][] all = TestData.clustered(N + 50, DIMS, 3);
    float[][] base = Arrays.copyOfRange(all, 0, N);
    float[][] queries = Arrays.copyOfRange(all, N, N + 50);
    IvfIndex ivf = new IvfIndex(DIMS, VectorSimilarity.COSINE,
        new IvfConfig(64, 16, quant, pqM, 2_000, 6f, 10));
    IntStream.range(0, N).parallel().forEach(i -> ivf.add(i, base[i]));
    assertTrue(ivf.isTrained());
    List<List<ScoredDoc>> truth = Datasets.groundTruth(base, queries, K, VectorSimilarity.COSINE);
    double recall = 0;
    for (int q = 0; q < queries.length; q++) {
      recall += ExactSearch.recall(ivf.search(queries[q], K, SearchParams.defaults(K), null).hits(),
          truth.get(q));
    }
    recall /= queries.length;
    assertTrue(recall >= minRecall, quant + " recall " + recall);
    if (quant != Quantization.NONE) {
      // quantized posting lists must be much smaller than the raw vectors they summarize
      assertTrue(ivf.stats().hotBytes() < ivf.stats().rawVectorBytes() / 2.5, ivf.stats().toString());
    }
  }

  @Test
  void ivfServesExactResultsBeforeTrainingAndHonoursFilters() {
    IvfIndex ivf = new IvfIndex(4, VectorSimilarity.EUCLIDEAN, IvfConfig.of(16, 4, Quantization.INT8, 2));
    for (int i = 0; i < 100; i++) {
      ivf.add(i, new float[] {i, 0, 0, 0});
    }
    assertFalse(ivf.isTrained());
    TopDocs td = ivf.search(new float[] {42, 0, 0, 0}, 3, SearchParams.defaults(3), null);
    assertEquals(42, td.hits().get(0).ord());
    assertTrue(td.strategy().contains("untrained"));
    BitSet odd = new BitSet();
    for (int i = 1; i < 100; i += 2) {
      odd.set(i);
    }
    td = ivf.search(new float[] {42, 0, 0, 0}, 2, SearchParams.defaults(2), odd);
    assertEquals(List.of(41, 43), td.hits().stream().map(ScoredDoc::ord).sorted().toList());

    ivf.train();
    assertTrue(ivf.isTrained());
    td = ivf.search(new float[] {42, 0, 0, 0}, 1, SearchParams.defaults(1).withNprobe(16), null);
    assertEquals(42, td.hits().get(0).ord());
  }
}
