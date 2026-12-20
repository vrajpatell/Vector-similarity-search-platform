package io.vse.search;

import io.vse.core.SearchParams;

/** A kNN clause: the query vector, how many neighbours and how hard to look. */
public record KnnQuery(float[] vector, int k, SearchParams params) {

  public KnnQuery {
    if (vector == null) {
      throw new IllegalArgumentException("knn.vector is required");
    }
    if (k <= 0) {
      throw new IllegalArgumentException("knn.k must be > 0");
    }
    if (params == null) {
      params = SearchParams.defaults(k);
    }
  }
}
