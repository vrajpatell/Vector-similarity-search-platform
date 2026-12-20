package io.vse.search;

import java.util.List;
import java.util.Map;

/** Search results with enough profiling detail to understand why a query was slow. */
public record SearchResponse(long tookMicros, List<Hit> hits, Profile profile) {

  public record Hit(String id, float score, Map<String, Object> source) {}

  public record Profile(String knnStrategy, long vectorsScored, int filterMatches,
                        int knnHits, int textHits, String fusion) {}
}
