package io.vse.core;

import java.util.BitSet;

/**
 * An approximate (or exact) nearest neighbour index over dense vectors addressed by dense integer
 * ordinals. Implementations must allow concurrent {@link #add} and {@link #search} calls.
 */
public interface VectorIndex {

  int dims();

  VectorSimilarity similarity();

  /**
   * Adds a vector under the given ordinal. Ordinals are assigned by the caller, must be unique and
   * should be dense. The vector is validated and copied.
   */
  void add(int ord, float[] vector);

  /** Returns the stored (prepared) vector for an ordinal, or {@code null} if absent. */
  float[] vector(int ord);

  /**
   * Finds the {@code k} most similar vectors.
   *
   * @param filter if non-null only ordinals whose bit is set may be returned
   */
  TopDocs search(float[] query, int k, SearchParams params, BitSet filter);

  /** Number of vectors indexed. */
  int size();

  /** One past the largest ordinal indexed. */
  int maxOrd();

  IndexStats stats();

  default float[] checkDims(float[] v) {
    if (v == null) {
      throw new IllegalArgumentException("vector must not be null");
    }
    if (v.length != dims()) {
      throw new IllegalArgumentException(
          "vector has " + v.length + " dimensions but the index expects " + dims());
    }
    return v;
  }
}
