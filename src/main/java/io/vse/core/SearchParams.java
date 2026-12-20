package io.vse.core;

/**
 * Per query tuning knobs.
 *
 * @param numCandidates size of the candidate queue ({@code ef} for HNSW, rescoring window for
 *     quantized IVF). Elasticsearch calls this {@code num_candidates}.
 * @param nprobe number of IVF lists to scan, or {@code null} for the index default
 * @param filterStrategy how to execute filtered searches
 * @param oversample rescoring multiplier for quantized indices, or {@code null} for the default
 */
public record SearchParams(int numCandidates, Integer nprobe, FilterStrategy filterStrategy,
                           Float oversample) {

  public SearchParams {
    if (numCandidates <= 0) {
      throw new IllegalArgumentException("num_candidates must be > 0");
    }
    if (nprobe != null && nprobe <= 0) {
      throw new IllegalArgumentException("nprobe must be > 0");
    }
    if (oversample != null && oversample < 1f) {
      throw new IllegalArgumentException("oversample must be >= 1");
    }
    if (filterStrategy == null) {
      filterStrategy = FilterStrategy.AUTO;
    }
  }

  /** Elasticsearch's default: {@code num_candidates = min(1.5 * k, 10000)}. */
  public static SearchParams defaults(int k) {
    return new SearchParams(Math.max(k, Math.min((int) Math.ceil(1.5 * k), 10_000)), null,
        FilterStrategy.AUTO, null);
  }

  public SearchParams withNumCandidates(int n) {
    return new SearchParams(n, nprobe, filterStrategy, oversample);
  }

  public SearchParams withNprobe(Integer n) {
    return new SearchParams(numCandidates, n, filterStrategy, oversample);
  }

  public SearchParams withFilterStrategy(FilterStrategy s) {
    return new SearchParams(numCandidates, nprobe, s, oversample);
  }
}
