package io.vse.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

class VectorUtilTest {

  private static float naiveDot(float[] a, float[] b) {
    double s = 0;
    for (int i = 0; i < a.length; i++) {
      s += a[i] * (double) b[i];
    }
    return (float) s;
  }

  @Test
  void unrolledKernelsMatchNaiveImplementationForAllTailLengths() {
    Random r = new Random(1);
    for (int dims = 1; dims <= 37; dims++) {
      float[] a = new float[dims];
      float[] b = new float[dims];
      byte[] c = new byte[dims];
      for (int i = 0; i < dims; i++) {
        a[i] = (float) r.nextGaussian();
        b[i] = (float) r.nextGaussian();
        c[i] = (byte) (r.nextInt(256) - 128);
      }
      assertEquals(naiveDot(a, b), VectorUtil.dot(a, b), 1e-4);
      double l2 = 0;
      double qc = 0;
      for (int i = 0; i < dims; i++) {
        l2 += (a[i] - b[i]) * (double) (a[i] - b[i]);
        qc += a[i] * (double) c[i];
      }
      assertEquals(l2, VectorUtil.squareDistance(a, b), 1e-3);
      assertEquals(qc, VectorUtil.dot(a, c), 1e-2);
      assertEquals(qc, VectorUtil.dot(a, c, 0), 1e-2);
    }
  }

  @Test
  void normalizeProducesUnitVectorsAndRejectsZero() {
    float[] v = VectorUtil.normalize(new float[] {3, 4});
    assertEquals(0.6f, v[0], 1e-6);
    assertEquals(0.8f, v[1], 1e-6);
    assertTrue(VectorUtil.isUnitVector(v, 1e-5f));
    assertThrows(IllegalArgumentException.class, () -> VectorUtil.normalize(new float[] {0, 0}));
  }

  @Test
  void similaritiesAreHigherForCloserVectors() {
    float[] q = {1, 0};
    float[] near = {0.9f, 0.1f};
    float[] far = {-1, 0.2f};
    for (VectorSimilarity s : VectorSimilarity.values()) {
      float[] pq = s.prepare(q);
      assertTrue(s.compare(pq, s.prepare(near)) > s.compare(pq, s.prepare(far)), s.name());
      assertTrue(s.compare(pq, s.prepare(far)) >= 0, s.name() + " must be non-negative");
    }
  }

  @Test
  void fromDotAgreesWithExactCompare() {
    Random r = new Random(3);
    for (VectorSimilarity s : VectorSimilarity.values()) {
      float[] a = s.prepare(new float[] {(float) r.nextGaussian(), (float) r.nextGaussian(), 1});
      float[] b = s.prepare(new float[] {(float) r.nextGaussian(), (float) r.nextGaussian(), 1});
      float viaDot = s.fromDot(VectorUtil.dot(a, b), VectorUtil.normSquared(a), VectorUtil.normSquared(b));
      assertEquals(s.compare(a, b), viaDot, 1e-4, s.name());
    }
  }

  @Test
  void cosinePrepareRejectsNonFinite() {
    assertThrows(IllegalArgumentException.class,
        () -> VectorSimilarity.COSINE.prepare(new float[] {1, Float.NaN}));
    assertEquals(VectorSimilarity.EUCLIDEAN, VectorSimilarity.parse("l2_norm"));
    assertEquals(VectorSimilarity.MAX_INNER_PRODUCT, VectorSimilarity.parse("max_inner_product"));
  }
}
