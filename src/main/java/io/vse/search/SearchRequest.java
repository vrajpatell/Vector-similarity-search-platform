package io.vse.search;

/**
 * A search request. Either or both of {@code knn} and {@code text} may be set; with both, results
 * are fused with {@code fusion}. The {@code filter} applies to both retrievers (pre-filtering).
 */
public record SearchRequest(KnnQuery knn, String text, Filter filter, int size, Fusion fusion,
                            boolean includeSource) {

  public sealed interface Fusion {
    record Rrf(int rankConstant, int windowSize) implements Fusion {}

    record Linear(float vectorWeight, float textWeight, int windowSize) implements Fusion {}
  }

  public SearchRequest {
    if (knn == null && (text == null || text.isBlank())) {
      throw new IllegalArgumentException("a search needs a [knn] clause, a [query], or both");
    }
    if (size <= 0) {
      size = knn != null ? knn.k() : 10;
    }
    if (fusion == null) {
      fusion = new Fusion.Rrf(60, Math.max(100, size));
    }
  }

  public static SearchRequest knn(KnnQuery knn) {
    return new SearchRequest(knn, null, null, knn.k(), null, true);
  }
}
