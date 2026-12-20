package io.vse.index.hnsw;

/**
 * HNSW build and search parameters.
 *
 * @param m max connections per node on upper layers (layer 0 allows {@code 2 * m})
 * @param efConstruction candidate list size during insertion; higher builds a better graph slower
 * @param exactSelectivity filters matching less than this fraction of the index are answered
 *     exactly by {@link io.vse.core.FilterStrategy#AUTO}
 * @param twoHopSelectivity filters matching less than this fraction (but above
 *     {@code exactSelectivity}) use 2-hop (ACORN-1 style) traversal under AUTO
 */
public record HnswConfig(int m, int efConstruction, double exactSelectivity,
                         double twoHopSelectivity) {

  public static final HnswConfig DEFAULT = new HnswConfig(16, 100, 0.01, 0.30);

  public HnswConfig {
    if (m < 2 || m > 512) {
      throw new IllegalArgumentException("m must be in [2, 512], got " + m);
    }
    if (efConstruction < 1) {
      throw new IllegalArgumentException("ef_construction must be > 0");
    }
    if (exactSelectivity < 0 || twoHopSelectivity < exactSelectivity || twoHopSelectivity > 1) {
      throw new IllegalArgumentException("need 0 <= exactSelectivity <= twoHopSelectivity <= 1");
    }
  }

  public static HnswConfig of(int m, int efConstruction) {
    return new HnswConfig(m, efConstruction, DEFAULT.exactSelectivity, DEFAULT.twoHopSelectivity);
  }
}
