package io.vse;

import io.vse.bench.Datasets;

/** Shared fixtures. */
public final class TestData {

  private TestData() {}

  public static float[][] clustered(int n, int dims, long seed) {
    return Datasets.gaussianMixture(n, dims, Math.max(5, n / 200), 0.35f, seed);
  }

  public static float[] randomVector(int dims, java.util.Random r) {
    float[] v = new float[dims];
    for (int i = 0; i < dims; i++) {
      v[i] = (float) r.nextGaussian();
    }
    return v;
  }
}
