package io.vse.core;

import java.util.List;

/**
 * Result of an index level search.
 *
 * @param hits hits sorted by descending score
 * @param visited number of vectors scored (the dominant cost of a vector search)
 * @param strategy human readable description of the execution path, surfaced by the profile API
 */
public record TopDocs(List<ScoredDoc> hits, long visited, String strategy) {

  public static TopDocs empty(String strategy) {
    return new TopDocs(List.of(), 0, strategy);
  }
}
