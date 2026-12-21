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
 * @param exactCostRatio base AUTO scan budget in multiples of {@code ef * m} documents.
 *     A graph search scores roughly {@code ef * m}
 *     vectors, and each of those costs several sequential-scan steps (random memory access, the
 *     visited set, the candidate queue), so scanning a few times more vectors is still cheaper.
 *     Calibrated at 4 on 5k, 20k and 100k vector runs, where the measured cost of a graph visit
 *     was 3–4x a scanned vector. The default adapts to cosine neighbourhoods. Other ratios
 *     remain fixed and 0 disables the rule.
 */
public record HnswConfig(int m, int efConstruction, double exactSelectivity,
                         double twoHopSelectivity, double exactCostRatio) {

  public static final HnswConfig DEFAULT = new HnswConfig(16, 100, 0.01, 0.30, 4.0);

  public HnswConfig(int m, int efConstruction, double exactSelectivity, double twoHopSelectivity) {
    this(m, efConstruction, exactSelectivity, twoHopSelectivity, DEFAULT_EXACT_COST_RATIO);
  }

  private static final double DEFAULT_EXACT_COST_RATIO = 4.0;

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
    if (exactCostRatio < 0 || Double.isNaN(exactCostRatio)) {
      throw new IllegalArgumentException("exact_cost_ratio must be >= 0");
    }
  }

  public static HnswConfig of(int m, int efConstruction) {
    return new HnswConfig(m, efConstruction, DEFAULT.exactSelectivity, DEFAULT.twoHopSelectivity,
        DEFAULT.exactCostRatio);
  }
}
