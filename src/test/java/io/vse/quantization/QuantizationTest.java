package io.vse.quantization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.TestData;
import io.vse.core.VectorUtil;
import java.util.Random;
import org.junit.jupiter.api.Test;

class QuantizationTest {

  @Test
  void scalarQuantizerReconstructsWithinOneStep() {
    float[][] sample = TestData.clustered(2_000, 16, 4);
    ScalarQuantizer sq = ScalarQuantizer.train(sample, 1f);
    float step = (sq.hi() - sq.lo()) / 255f;
    for (float[] v : sample) {
      float[] r = sq.decode(sq.encode(v));
      for (int i = 0; i < v.length; i++) {
        assertEquals(v[i], r[i], step / 2 + 1e-4f);
      }
    }
  }

  @Test
  void asymmetricDotMatchesDotOfReconstruction() {
    float[][] sample = TestData.clustered(1_000, 24, 5);
    ScalarQuantizer sq = ScalarQuantizer.train(sample, ScalarQuantizer.defaultConfidence(24));
    Random r = new Random(9);
    float[] q = TestData.randomVector(24, r);
    for (int i = 0; i < 50; i++) {
      byte[] code = sq.encode(sample[i]);
      float expected = VectorUtil.dot(q, sq.decode(code));
      assertEquals(expected, sq.dot(q, VectorUtil.sum(q), code), 1e-3f * Math.max(1, Math.abs(expected)));
      byte[] flat = new byte[48];
      System.arraycopy(code, 0, flat, 24, 24);
      assertEquals(expected, sq.dot(q, VectorUtil.sum(q), flat, 24), 1e-3f * Math.max(1, Math.abs(expected)));
    }
  }

  @Test
  void productQuantizerAdcEqualsDotWithDecodedVector() {
    float[][] sample = TestData.clustered(3_000, 30, 6); // 30 dims / 4 subspaces = uneven split
    ProductQuantizer pq = ProductQuantizer.train(sample, 4, 6, 1);
    float[] q = TestData.randomVector(30, new Random(2));
    float[] table = pq.dotTable(q);
    double relErr = 0;
    for (int i = 0; i < 100; i++) {
      byte[] code = pq.encode(sample[i]);
      float exact = VectorUtil.dot(q, pq.decode(code));
      assertEquals(exact, pq.adcDot(table, code, 0), 1e-3f * Math.max(1, Math.abs(exact)));
      relErr += VectorUtil.squareDistance(sample[i], pq.decode(code)) / VectorUtil.normSquared(sample[i]);
    }
    assertTrue(relErr / 100 < 0.2, "pq reconstruction error too high: " + relErr / 100);
  }

  @Test
  void kmeansFindsWellSeparatedClusters() {
    float[][] data = new float[300][];
    Random r = new Random(1);
    for (int i = 0; i < 300; i++) {
      float c = (i % 3) * 100f;
      data[i] = new float[] {c + (float) r.nextGaussian(), c + (float) r.nextGaussian()};
    }
    float[][] centroids = KMeans.fit(data, 3, 10, 3);
    for (int i = 0; i < 300; i++) {
      float[] c = centroids[KMeans.nearest(data[i], centroids)];
      assertTrue(VectorUtil.squareDistance(c, data[i]) < 50, "point assigned to a distant cluster");
    }
  }
}
