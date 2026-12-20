package io.vse.quantization;

import io.vse.core.VectorUtil;

/**
 * Product quantization (Jégou et al., 2011). A vector is split into {@code m} sub-vectors, each
 * replaced by the id of its nearest centroid in a per-subspace codebook of up to 256 entries, so
 * a vector compresses to {@code m} bytes (e.g. 128 floats = 512 bytes -> 16 bytes, 32x).
 *
 * <p>Queries use asymmetric distance computation (ADC): a {@code m x 256} table of
 * {@code q_sub · centroid} is computed once per query and every code is then scored with
 * {@code m} table lookups.
 */
public final class ProductQuantizer {

  private final int dims;
  private final int m;
  private final int ksub;
  private final int[] offsets; // subspace j covers [offsets[j], offsets[j+1])
  private final float[][][] codebooks; // [m][ksub][subDims]

  private ProductQuantizer(int dims, int m, int ksub, int[] offsets, float[][][] codebooks) {
    this.dims = dims;
    this.m = m;
    this.ksub = ksub;
    this.offsets = offsets;
    this.codebooks = codebooks;
  }

  public static ProductQuantizer train(float[][] sample, int m, int iterations, long seed) {
    if (sample.length == 0) {
      throw new IllegalArgumentException("empty sample");
    }
    int dims = sample[0].length;
    if (m <= 0 || m > dims) {
      throw new IllegalArgumentException("pq m must be in [1, dims], got " + m);
    }
    int ksub = Math.min(256, sample.length);
    int[] offsets = new int[m + 1];
    for (int j = 0; j <= m; j++) {
      offsets[j] = (int) ((long) j * dims / m);
    }
    float[][][] codebooks = new float[m][][];
    for (int j = 0; j < m; j++) {
      int from = offsets[j];
      int len = offsets[j + 1] - from;
      float[][] sub = new float[sample.length][len];
      for (int i = 0; i < sample.length; i++) {
        System.arraycopy(sample[i], from, sub[i], 0, len);
      }
      codebooks[j] = KMeans.fit(sub, ksub, iterations, seed + j);
    }
    return new ProductQuantizer(dims, m, codebooks[0].length, offsets, codebooks);
  }

  public int m() {
    return m;
  }

  public byte[] encode(float[] v) {
    byte[] code = new byte[m];
    for (int j = 0; j < m; j++) {
      int from = offsets[j];
      int len = offsets[j + 1] - from;
      float[][] cb = codebooks[j];
      int best = 0;
      float bestDist = Float.MAX_VALUE;
      for (int c = 0; c < cb.length; c++) {
        float d = VectorUtil.squareDistance(v, from, cb[c], 0, len);
        if (d < bestDist) {
          bestDist = d;
          best = c;
        }
      }
      code[j] = (byte) best;
    }
    return code;
  }

  public float[] decode(byte[] code) {
    float[] out = new float[dims];
    for (int j = 0; j < m; j++) {
      float[] c = codebooks[j][code[j] & 0xFF];
      System.arraycopy(c, 0, out, offsets[j], c.length);
    }
    return out;
  }

  /** Builds the ADC lookup table {@code table[j * ksub + c] = q_j · codebook[j][c]}. */
  public float[] dotTable(float[] query) {
    float[] table = new float[m * ksub];
    for (int j = 0; j < m; j++) {
      int from = offsets[j];
      int len = offsets[j + 1] - from;
      float[][] cb = codebooks[j];
      for (int c = 0; c < cb.length; c++) {
        table[j * ksub + c] = VectorUtil.dot(query, from, cb[c], 0, len);
      }
    }
    return table;
  }

  /** Approximates {@code q · decode(code)} with {@code m} table lookups. */
  public float adcDot(float[] table, byte[] codes, int codeOffset) {
    float sum = 0f;
    for (int j = 0, base = 0; j < m; j++, base += ksub) {
      sum += table[base + (codes[codeOffset + j] & 0xFF)];
    }
    return sum;
  }

  public long codebookBytes() {
    return (long) ksub * dims * Float.BYTES;
  }
}
