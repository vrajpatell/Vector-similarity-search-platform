package io.vse.text;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.core.ScoredDoc;
import java.util.BitSet;
import java.util.List;
import org.junit.jupiter.api.Test;

class Bm25IndexTest {

  @Test
  void analyzerLowercasesDropsStopWordsAndStemsPlurals() {
    assertEquals(List.of("running", "shoe", "kid", "berry"),
        new Analyzer().analyze("The Running SHOES for kids, berries!"));
  }

  @Test
  void ranksByTermRarityAndFrequency() {
    Bm25Index idx = new Bm25Index();
    idx.add(0, "red running shoes for trail running");
    idx.add(1, "blue running shirt");
    idx.add(2, "red dress");
    idx.add(3, "trail map and compass");
    List<ScoredDoc> hits = idx.search("trail running", 10, null);
    assertEquals(0, hits.get(0).ord(), "doc with both terms, running twice, ranks first");
    assertEquals(3, hits.size());
    assertTrue(hits.get(0).score() > hits.get(1).score());
  }

  @Test
  void filterRestrictsResults() {
    Bm25Index idx = new Bm25Index();
    idx.add(0, "vector search");
    idx.add(1, "vector database");
    BitSet only1 = new BitSet();
    only1.set(1);
    List<ScoredDoc> hits = idx.search("vector", 10, only1);
    assertEquals(1, hits.size());
    assertEquals(1, hits.get(0).ord());
    assertTrue(idx.search("missing", 10, null).isEmpty());
    assertTrue(idx.search("the of and", 10, null).isEmpty());
  }
}
