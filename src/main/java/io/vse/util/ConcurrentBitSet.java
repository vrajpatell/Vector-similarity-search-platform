package io.vse.util;

import java.util.BitSet;
import java.util.concurrent.atomic.AtomicLongArray;

/** A lock free, growable bit set. Used for tombstones and keyword postings. */
public final class ConcurrentBitSet {

  private static final int WORDS_PER_PAGE = 1024; // 65,536 bits per page
  private final PagedArray<AtomicLongArray> pages = new PagedArray<>();

  /** Sets the bit; returns true if this call changed it (exactly one racing caller wins). */
  public boolean set(int bit) {
    int word = bit >>> 6;
    AtomicLongArray page = pageForWrite(word / WORDS_PER_PAGE);
    long mask = 1L << bit;
    int idx = word % WORDS_PER_PAGE;
    long cur;
    do {
      cur = page.get(idx);
      if ((cur & mask) != 0) {
        return false;
      }
    } while (!page.compareAndSet(idx, cur, cur | mask));
    return true;
  }

  public void clear(int bit) {
    int word = bit >>> 6;
    AtomicLongArray page = pages.get(word / WORDS_PER_PAGE);
    if (page == null) {
      return;
    }
    long mask = 1L << bit;
    int idx = word % WORDS_PER_PAGE;
    long cur;
    do {
      cur = page.get(idx);
      if ((cur & mask) == 0) {
        return;
      }
    } while (!page.compareAndSet(idx, cur, cur & ~mask));
  }

  public boolean get(int bit) {
    int word = bit >>> 6;
    AtomicLongArray page = pages.get(word / WORDS_PER_PAGE);
    return page != null && (page.get(word % WORDS_PER_PAGE) & (1L << bit)) != 0;
  }

  /** Copies bits {@code [0, maxExclusive)} into a {@link BitSet} snapshot. */
  public BitSet snapshot(int maxExclusive) {
    int words = (maxExclusive + 63) >>> 6;
    long[] out = new long[words];
    for (int w = 0; w < words; w++) {
      AtomicLongArray page = pages.get(w / WORDS_PER_PAGE);
      if (page != null) {
        out[w] = page.get(w % WORDS_PER_PAGE);
      }
    }
    if (words > 0 && (maxExclusive & 63) != 0) {
      out[words - 1] &= (1L << maxExclusive) - 1;
    }
    return BitSet.valueOf(out);
  }

  private AtomicLongArray pageForWrite(int pageIndex) {
    AtomicLongArray page = pages.get(pageIndex);
    if (page != null) {
      return page;
    }
    synchronized (this) {
      page = pages.get(pageIndex);
      if (page == null) {
        page = new AtomicLongArray(WORDS_PER_PAGE);
        pages.set(pageIndex, page);
      }
      return page;
    }
  }
}
