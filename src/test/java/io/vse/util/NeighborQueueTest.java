package io.vse.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.core.ScoredDoc;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class NeighborQueueTest {

  @Test
  void sortableIntRoundTripsAndPreservesOrder() {
    float[] values = {-Float.MAX_VALUE, -2f, -1f, -0.5f, 0f, 0.25f, 1f, 3f, Float.MAX_VALUE};
    for (int i = 0; i < values.length; i++) {
      assertEquals(values[i], NeighborQueue.sortableIntToFloat(NeighborQueue.sortableInt(values[i])));
      if (i > 0) {
        assertTrue(NeighborQueue.sortableInt(values[i - 1]) < NeighborQueue.sortableInt(values[i]));
      }
    }
  }

  @Test
  void minQueueKeepsTopKIncludingNegativeScores() {
    Random r = new Random(5);
    List<ScoredDoc> all = new ArrayList<>();
    NeighborQueue q = new NeighborQueue(4, false);
    for (int i = 0; i < 1000; i++) {
      float s = (float) r.nextGaussian();
      all.add(new ScoredDoc(i, s));
      q.insertWithOverflow(i, s, 10);
    }
    Collections.sort(all);
    assertEquals(all.subList(0, 10), q.drainDescending());
  }

  @Test
  void maxQueuePopsBestFirst() {
    NeighborQueue q = new NeighborQueue(2, true);
    q.add(1, 0.1f);
    q.add(2, 0.9f);
    q.add(3, 0.5f);
    assertEquals(0.9f, q.topScore());
    assertEquals(2, q.pop());
    assertEquals(3, q.pop());
    assertEquals(1, q.pop());
    assertTrue(q.isEmpty());
  }

  @Test
  void intHashSetBehavesLikeASet() {
    IntHashSet s = new IntHashSet(4);
    for (int i = 0; i < 10_000; i += 3) {
      assertTrue(s.add(i));
    }
    for (int i = 0; i < 10_000; i++) {
      assertEquals(i % 3 == 0, s.contains(i));
    }
    assertFalse(s.add(3));
    assertEquals(3334, s.size());
  }

  @Test
  void pagedArrayGrowsAndReturnsNullForUnsetSlots() {
    PagedArray<String> a = new PagedArray<>();
    assertNull(a.get(1_000_000));
    a.set(1_000_000, "x");
    a.set(3, "y");
    assertEquals("x", a.get(1_000_000));
    assertEquals("y", a.get(3));
    assertNull(a.get(4));
  }

  @Test
  void concurrentBitSetSupportsParallelWritersAndSnapshots() throws Exception {
    ConcurrentBitSet bits = new ConcurrentBitSet();
    ExecutorService pool = Executors.newFixedThreadPool(8);
    for (int t = 0; t < 8; t++) {
      int offset = t;
      pool.submit(() -> {
        for (int i = offset; i < 200_000; i += 8) {
          if (i % 5 == 0) {
            bits.set(i);
          }
        }
      });
    }
    pool.shutdown();
    assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
    BitSet snap = bits.snapshot(200_000);
    assertEquals(40_000, snap.cardinality());
    assertFalse(bits.set(10)); // already set
    bits.clear(10);
    assertFalse(bits.get(10));
    assertEquals(2, bits.snapshot(11).cardinality()); // {0, 5}; 10 was cleared
  }
}
