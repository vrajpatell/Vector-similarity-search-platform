package io.vse.search;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.vse.core.ScoredDoc;
import java.util.List;
import org.junit.jupiter.api.Test;

class HybridFusionTest {

  @Test
  void rrfRewardsDocumentsRankedByBothRetrievers() {
    List<ScoredDoc> knn = List.of(new ScoredDoc(1, 0.99f), new ScoredDoc(2, 0.98f), new ScoredDoc(3, 0.5f));
    List<ScoredDoc> bm25 = List.of(new ScoredDoc(4, 12f), new ScoredDoc(2, 11f), new ScoredDoc(3, 2f));
    List<ScoredDoc> fused = HybridFusion.rrf(List.of(knn, bm25), 60, 3);
    assertEquals(2, fused.get(0).ord()); // rank 2 + rank 2 beats rank 1 + absent
    assertEquals(1f / 62 + 1f / 62, fused.get(0).score(), 1e-6);
    assertEquals(3, fused.size());
  }

  @Test
  void linearFusionNormalizesScoreScales() {
    List<ScoredDoc> knn = List.of(new ScoredDoc(1, 0.9f), new ScoredDoc(2, 0.8f));
    List<ScoredDoc> bm25 = List.of(new ScoredDoc(2, 30f), new ScoredDoc(1, 10f));
    // knn heavily weighted -> doc 1 wins; bm25 heavily weighted -> doc 2 wins
    assertEquals(1, HybridFusion.linear(List.of(knn, bm25), new float[] {0.9f, 0.1f}, 2).get(0).ord());
    assertEquals(2, HybridFusion.linear(List.of(knn, bm25), new float[] {0.1f, 0.9f}, 2).get(0).ord());
  }
}
