package io.vse.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class PostingListTest {

  private static BitSet bits(PostingList p, int max) {
    BitSet out = new BitSet();
    p.orInto(out, max);
    return out;
  }

  @Test
  void singletonAllocatesNoArrayAndNoBitmapPage() {
    PostingList p = new PostingList();
    p.add(1_000_000);
    assertEquals(PostingList.Kind.SINGLE, p.kind());
    assertEquals(40, p.estimatedBytes());
    assertTrue(p.contains(1_000_000));
    assertFalse(p.contains(999_999));
    assertEquals(1, p.size());
    assertEquals(new BitSet(), bits(p, 1_000_000), "maxExclusive is respected");
    assertEquals(1, bits(p, 1_000_001).cardinality());
  }

  @Test
  void sparseKeepsOutOfOrderOrdinalsAndDeduplicatesRepeats() {
    PostingList p = new PostingList();
    int[] ords = {90, 3, 3, 500_000, 17, 17, 17, 4};
    for (int o : ords) {
      p.add(o);
    }
    assertEquals(PostingList.Kind.SPARSE, p.kind());
    assertEquals(5, p.size());
    BitSet expected = new BitSet();
    for (int o : ords) {
      expected.set(o);
    }
    assertEquals(expected, bits(p, Integer.MAX_VALUE));
    BitSet below100 = new BitSet();
    below100.set(3);
    below100.set(4);
    below100.set(17);
    below100.set(90);
    assertEquals(below100, bits(p, 100));
  }

  @Test
  void promotesToDenseOnceTheArrayOutgrowsTheBitmap() {
    PostingList p = new PostingList();
    // Every ordinal in [0, 4096): one 8 KiB page beats a 16 KiB int array, so it must promote.
    for (int i = 0; i < 4096; i++) {
      p.add(i);
    }
    assertEquals(PostingList.Kind.DENSE, p.kind());
    assertEquals(4096, p.size());
    assertTrue(p.estimatedBytes() < 9_000, "one page: " + p.estimatedBytes());
    BitSet expected = new BitSet();
    expected.set(0, 4096);
    assertEquals(expected, bits(p, 10_000));
    // Writes after promotion land in the bitmap.
    p.add(70_000);
    assertTrue(p.contains(70_000));
  }

  @Test
  void widelySpreadOrdinalsStaySparse() {
    PostingList p = new PostingList();
    // 1,000 ordinals spread over 1,000 pages: a bitmap would take ~8 MiB, the array ~6 KiB.
    for (int i = 0; i < 1000; i++) {
      p.add(i * 65_536 + 7);
    }
    assertEquals(PostingList.Kind.SPARSE, p.kind());
    assertTrue(p.estimatedBytes() < 8_000, "bytes " + p.estimatedBytes());
    assertEquals(1000, bits(p, Integer.MAX_VALUE).cardinality());
  }

  @Test
  void neverMuchLargerThanTheCheaperRepresentation() {
    Random rnd = new Random(7);
    for (int trial = 0; trial < 50; trial++) {
      int n = 1 + rnd.nextInt(20_000);
      int span = 1 + rnd.nextInt(2_000_000);
      PostingList p = new PostingList();
      BitSet ref = new BitSet();
      for (int i = 0; i < n; i++) {
        int o = rnd.nextInt(span);
        p.add(o);
        ref.set(o);
      }
      assertEquals(ref, bits(p, Integer.MAX_VALUE));
      long array = 40 + 16 + 4L * n;
      long pages = (span - 1) / 65_536 + 1;
      long bitmap = 40 + 32 + 4 * pages + pages * (16 + 8192);
      long best = Math.min(array, bitmap);
      assertTrue(p.estimatedBytes() <= 2 * best + 64,
          "n=" + n + " span=" + span + " bytes=" + p.estimatedBytes() + " best=" + best);
    }
  }

  @Test
  void rejectsNegativeOrdinals() {
    assertThrows(IllegalArgumentException.class, () -> new PostingList().add(-1));
  }

  @Test
  void concurrentOutOfOrderInsertsAcrossPromotionLoseNothing() throws Exception {
    int threads = 8;
    int perThread = 20_000;
    for (int round = 0; round < 20; round++) {
      PostingList p = new PostingList();
      List<Integer> all = new ArrayList<>();
      for (int i = 0; i < threads * perThread; i++) {
        all.add(i * 3); // span 480k ordinals, 160k entries: promotes mid-run
      }
      Collections.shuffle(all, new Random(round));
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch start = new CountDownLatch(1);
      AtomicBoolean readerFailed = new AtomicBoolean();
      for (int t = 0; t < threads; t++) {
        List<Integer> mine = all.subList(t * perThread, (t + 1) * perThread);
        pool.execute(() -> {
          try {
            start.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          for (int o : mine) {
            p.add(o);
          }
        });
      }
      Thread reader = new Thread(() -> {
        // Concurrent readers must only ever see ordinals that were added (multiples of 3).
        for (int i = 0; i < 200; i++) {
          BitSet seen = bits(p, Integer.MAX_VALUE);
          for (int o = seen.nextSetBit(0); o >= 0; o = seen.nextSetBit(o + 1)) {
            if (o % 3 != 0) {
              readerFailed.set(true);
            }
          }
        }
      });
      reader.start();
      start.countDown();
      pool.shutdown();
      assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS));
      reader.join();
      assertFalse(readerFailed.get());
      assertEquals(PostingList.Kind.DENSE, p.kind());
      BitSet got = bits(p, Integer.MAX_VALUE);
      assertEquals(threads * perThread, got.cardinality(), "round " + round);
      for (int o : all) {
        assertTrue(got.get(o));
      }
    }
  }

  @Test
  void bitSetOrIntoAndCardinalityMatchSnapshot() {
    ConcurrentBitSet b = new ConcurrentBitSet();
    Random rnd = new Random(3);
    BitSet ref = new BitSet();
    for (int i = 0; i < 5000; i++) {
      int o = rnd.nextInt(300_000);
      b.set(o);
      ref.set(o);
    }
    assertEquals(ref.cardinality(), b.cardinality());
    for (int max : new int[] {0, 1, 63, 64, 65_535, 65_536, 65_537, 131_072, 299_999, 400_000}) {
      BitSet viaOr = new BitSet();
      b.orInto(viaOr, max);
      assertEquals(b.snapshot(max), viaOr, "max " + max);
      assertEquals(ref.get(0, max), viaOr, "max " + max);
    }
  }
}
