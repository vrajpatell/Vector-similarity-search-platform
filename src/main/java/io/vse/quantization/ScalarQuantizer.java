package io.vse.quantization;

import io.vse.core.VectorUtil;
import java.util.Arrays;

/**
 * Per-index int8 scalar quantization: every component is clamped to a confidence interval
 * {@code [lo, hi]} learned from a sample and mapped linearly onto 256 levels. Cuts vector memory
 * 4x.
 *
 * <p>Scoring is <em>asymmetric</em>: the query stays in float and we compute
 * {@code q·x̂ = a·Σq + s·Σ q_i c_i} where {@code x̂_i = a + s·c_i} is the reconstruction. That is a
 * single float-by-byte dot product plus a correction, and is more accurate than quantizing the
 * query too.
 */
public final class ScalarQuantizer {

  private final float lo;
  private final float scale;
  private final float offset; // a = lo + 128 * scale, so x̂ = a + scale * signedCode

  public ScalarQuantizer(float lo, float hi) {
    if (!(hi > lo)) {
      hi = lo + 1e-6f;
    }
    this.lo = lo;
    this.scale = (hi - lo) / 255f;
    this.offset = lo + 128f * scale;
  }

  /**
   * Learns the clamping interval as the central {@code confidence} quantile range of all
   * components in the sample (Lucene uses {@code 1 - 1/(dims+1)}), which keeps a handful of
   * outliers from wasting most of the 256 levels.
   */
  public static ScalarQuantizer train(float[][] sample, float confidence) {
    if (sample.length == 0) {
      throw new IllegalArgumentException("empty sample");
    }
    int dims = sample[0].length;
    float[] all = new float[sample.length * dims];
    for (int i = 0; i < sample.length; i++) {
      System.arraycopy(sample[i], 0, all, i * dims, dims);
    }
    Arrays.parallelSort(all);
    double tail = (1.0 - confidence) / 2.0;
    int loIdx = (int) Math.floor(tail * (all.length - 1));
    int hiIdx = (int) Math.ceil((1.0 - tail) * (all.length - 1));
    return new ScalarQuantizer(all[loIdx], all[hiIdx]);
  }

  public static float defaultConfidence(int dims) {
    return Math.max(0.9f, 1f - 1f / (dims + 1));
  }

  public byte[] encode(float[] v) {
    byte[] out = new byte[v.length];
    for (int i = 0; i < v.length; i++) {
      int q = Math.round((v[i] - lo) / scale);
      q = Math.max(0, Math.min(255, q));
      out[i] = (byte) (q - 128);
    }
    return out;
  }

  public float[] decode(byte[] code) {
    float[] out = new float[code.length];
    for (int i = 0; i < code.length; i++) {
      out[i] = offset + scale * code[i];
    }
    return out;
  }

  /** {@code ||x̂||²}: stored per vector so L2 can be derived from the dot product. */
  public float reconstructedNormSq(byte[] code) {
    return VectorUtil.normSquared(decode(code));
  }

  /** Estimates {@code q · x̂}; {@code querySum} is {@code Σ q_i}, computed once per query. */
  public float dot(float[] query, float querySum, byte[] code) {
    return offset * querySum + scale * VectorUtil.dot(query, code);
  }

  /** Same as {@link #dot(float[], float, byte[])} for a code stored at {@code off} in a flat array. */
  public float dot(float[] query, float querySum, byte[] codes, int off) {
    return offset * querySum + scale * VectorUtil.dot(query, codes, off);
  }

  public float lo() {
    return lo;
  }

  public float hi() {
    return lo + 255f * scale;
  }
}
