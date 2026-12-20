package io.vse.search;

import io.vse.core.ScoredDoc;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Combines ranked lists from different retrievers (kNN, BM25) into one ranking. */
public final class HybridFusion {

  private HybridFusion() {}

  /**
   * Reciprocal Rank Fusion (Cormack et al., 2009): {@code score(d) = Σ 1 / (c + rank_i(d))}. Uses
   * ranks only, so it needs no score calibration between retrievers; this is what Elasticsearch's
   * {@code rrf} retriever implements.
   */
  public static List<ScoredDoc> rrf(List<List<ScoredDoc>> rankings, int rankConstant, int size) {
    if (rankConstant < 1) {
      throw new IllegalArgumentException("rank_constant must be >= 1");
    }
    Map<Integer, Float> fused = new HashMap<>();
    for (List<ScoredDoc> ranking : rankings) {
      for (int r = 0; r < ranking.size(); r++) {
        fused.merge(ranking.get(r).ord(), 1f / (rankConstant + r + 1), Float::sum);
      }
    }
    return top(fused, size);
  }

  /**
   * Convex combination of min-max normalized scores. Better than RRF when one retriever is known
   * to be stronger and scores are informative, but sensitive to score distributions.
   */
  public static List<ScoredDoc> linear(List<List<ScoredDoc>> rankings, float[] weights, int size) {
    if (weights.length != rankings.size()) {
      throw new IllegalArgumentException("need one weight per ranking");
    }
    Map<Integer, Float> fused = new HashMap<>();
    for (int i = 0; i < rankings.size(); i++) {
      List<ScoredDoc> ranking = rankings.get(i);
      if (ranking.isEmpty()) {
        continue;
      }
      float min = Float.MAX_VALUE;
      float max = -Float.MAX_VALUE;
      for (ScoredDoc d : ranking) {
        min = Math.min(min, d.score());
        max = Math.max(max, d.score());
      }
      float range = max - min;
      for (ScoredDoc d : ranking) {
        float norm = range == 0f ? 1f : (d.score() - min) / range;
        fused.merge(d.ord(), weights[i] * norm, Float::sum);
      }
    }
    return top(fused, size);
  }

  private static List<ScoredDoc> top(Map<Integer, Float> fused, int size) {
    List<ScoredDoc> all = new ArrayList<>(fused.size());
    fused.forEach((ord, score) -> all.add(new ScoredDoc(ord, score)));
    all.sort(null);
    return all.size() > size ? new ArrayList<>(all.subList(0, size)) : all;
  }
}
