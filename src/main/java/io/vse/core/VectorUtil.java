package io.vse.core;

/**
 * Low level vector math. Loops are manually unrolled with independent accumulators so the JIT
 * can keep several multiply-adds in flight (and auto-vectorize where it is able to). This is the
 * hottest code in the engine: every graph hop, every IVF posting and every rescore goes through it.
 */
public final class VectorUtil {

  private VectorUtil() {}

  public static float dot(float[] a, float[] b) {
    checkSameLength(a, b);
    int i = 0;
    int bound = a.length & ~3;
    float s0 = 0f, s1 = 0f, s2 = 0f, s3 = 0f;
    for (; i < bound; i += 4) {
      s0 += a[i] * b[i];
      s1 += a[i + 1] * b[i + 1];
      s2 += a[i + 2] * b[i + 2];
      s3 += a[i + 3] * b[i + 3];
    }
    float sum = (s0 + s1) + (s2 + s3);
    for (; i < a.length; i++) {
      sum += a[i] * b[i];
    }
    return sum;
  }

  /** Dot product of {@code a[aOff..aOff+len)} and {@code b[bOff..bOff+len)}. */
  public static float dot(float[] a, int aOff, float[] b, int bOff, int len) {
    float sum = 0f;
    for (int i = 0; i < len; i++) {
      sum += a[aOff + i] * b[bOff + i];
    }
    return sum;
  }

  public static float squareDistance(float[] a, float[] b) {
    checkSameLength(a, b);
    int i = 0;
    int bound = a.length & ~3;
    float s0 = 0f, s1 = 0f, s2 = 0f, s3 = 0f;
    for (; i < bound; i += 4) {
      float d0 = a[i] - b[i];
      float d1 = a[i + 1] - b[i + 1];
      float d2 = a[i + 2] - b[i + 2];
      float d3 = a[i + 3] - b[i + 3];
      s0 += d0 * d0;
      s1 += d1 * d1;
      s2 += d2 * d2;
      s3 += d3 * d3;
    }
    float sum = (s0 + s1) + (s2 + s3);
    for (; i < a.length; i++) {
      float d = a[i] - b[i];
      sum += d * d;
    }
    return sum;
  }

  /** Squared L2 distance of a slice of {@code a} against a slice of {@code b}. */
  public static float squareDistance(float[] a, int aOff, float[] b, int bOff, int len) {
    float sum = 0f;
    for (int i = 0; i < len; i++) {
      float d = a[aOff + i] - b[bOff + i];
      sum += d * d;
    }
    return sum;
  }

  /** Mixed precision dot product used by asymmetric scalar quantization scoring. */
  public static float dot(float[] q, byte[] codes) {
    if (q.length != codes.length) {
      throw new IllegalArgumentException("dimension mismatch: " + q.length + " != " + codes.length);
    }
    int i = 0;
    int bound = q.length & ~3;
    float s0 = 0f, s1 = 0f, s2 = 0f, s3 = 0f;
    for (; i < bound; i += 4) {
      s0 += q[i] * codes[i];
      s1 += q[i + 1] * codes[i + 1];
      s2 += q[i + 2] * codes[i + 2];
      s3 += q[i + 3] * codes[i + 3];
    }
    float sum = (s0 + s1) + (s2 + s3);
    for (; i < q.length; i++) {
      sum += q[i] * codes[i];
    }
    return sum;
  }

  /** {@code Σ q_i * codes[off + i]} over {@code q.length} components. */
  public static float dot(float[] q, byte[] codes, int off) {
    int i = 0;
    int bound = q.length & ~3;
    float s0 = 0f, s1 = 0f, s2 = 0f, s3 = 0f;
    for (; i < bound; i += 4) {
      s0 += q[i] * codes[off + i];
      s1 += q[i + 1] * codes[off + i + 1];
      s2 += q[i + 2] * codes[off + i + 2];
      s3 += q[i + 3] * codes[off + i + 3];
    }
    float sum = (s0 + s1) + (s2 + s3);
    for (; i < q.length; i++) {
      sum += q[i] * codes[off + i];
    }
    return sum;
  }

  public static float sum(float[] a) {
    float s = 0f;
    for (float v : a) {
      s += v;
    }
    return s;
  }

  public static float normSquared(float[] a) {
    return dot(a, a);
  }

  public static float norm(float[] a) {
    return (float) Math.sqrt(normSquared(a));
  }

  public static boolean isUnitVector(float[] a, float tolerance) {
    return Math.abs(normSquared(a) - 1f) <= tolerance;
  }

  /** Returns a unit-length copy. Zero vectors cannot be normalized and are rejected. */
  public static float[] normalize(float[] a) {
    float[] copy = a.clone();
    normalizeInPlace(copy);
    return copy;
  }

  public static void normalizeInPlace(float[] a) {
    float n = norm(a);
    if (n == 0f) {
      throw new IllegalArgumentException("cannot normalize a zero-length vector");
    }
    float inv = 1f / n;
    for (int i = 0; i < a.length; i++) {
      a[i] *= inv;
    }
  }

  public static void checkFinite(float[] a) {
    for (int i = 0; i < a.length; i++) {
      if (!Float.isFinite(a[i])) {
        throw new IllegalArgumentException("vector contains non-finite value at index " + i);
      }
    }
  }

  private static void checkSameLength(float[] a, float[] b) {
    if (a.length != b.length) {
      throw new IllegalArgumentException("dimension mismatch: " + a.length + " != " + b.length);
    }
  }
}
