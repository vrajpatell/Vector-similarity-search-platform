package io.vse.core;

import java.util.Locale;

/**
 * How a filtered approximate search is executed.
 *
 * <ul>
 *   <li>{@link #EXACT}: brute force over the documents that match the filter. Perfect recall and
 *       the cheapest option when the filter is very selective.
 *   <li>{@link #FILTERED_TRAVERSAL}: walk the full graph but only collect documents matching the
 *       filter (Lucene/Elasticsearch behaviour). Works well for permissive filters.
 *   <li>{@link #TWO_HOP}: ACORN-1 style traversal. Documents rejected by the filter are never
 *       scored; instead their neighbour lists are expanded, so the search moves through the
 *       predicate subgraph with a 2-hop neighbourhood. Cuts distance computations substantially for
 *       mid-selectivity filters.
 *   <li>{@link #AUTO}: chosen from match count, selectivity and index statistics.
 * </ul>
 */
public enum FilterStrategy {
  AUTO,
  EXACT,
  FILTERED_TRAVERSAL,
  TWO_HOP;

  public static FilterStrategy parse(String s) {
    return valueOf(s.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
  }
}
