package io.vse.util;

import java.util.BitSet;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * A lock free, growable bit set. Used for tombstones and for dense metadata postings (see
 * {@link PostingList}).
 *
 * <p>Bits live in 8 KiB pages of 65,536 bits, allocated on first write. The page directory is a
 * plain array republished through a volatile field when it grows; pages themselves are never
 * copied, so a concurrent {@link #set} can never be lost to a resize. Earlier versions kept the
 * directory in a {@link PagedArray}, whose first 4,096-slot page added 16 KiB to every set; that
 * fixed cost dominated when the engine kept one set per distinct metadata value.
 */
public final class ConcurrentBitSet {

  static final int WORDS_PER_PAGE = 1024; // 65,536 bits per page
  static final int PAGE_BYTES = 16 + 8 * WORDS_PER_PAGE;

  private volatile AtomicLongArray[] pages = new AtomicLongArray[0];

  /** Sets the bit; returns true if this call changed it (exactly one racing caller wins). */
  public boolean set(int bit) {
    if (bit < 0) {
      throw new IndexOutOfBoundsException(bit);
    }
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
    AtomicLongArray page = page(bit);
    if (page == null) {
      return;
    }
    long mask = 1L << bit;
    int idx = (bit >>> 6) % WORDS_PER_PAGE;
    long cur;
    do {
      cur = page.get(idx);
      if ((cur & mask) == 0) {
        return;
      }
    } while (!page.compareAndSet(idx, cur, cur & ~mask));
  }

  public boolean get(int bit) {
    AtomicLongArray page = page(bit);
    return page != null && (page.get((bit >>> 6) % WORDS_PER_PAGE) & (1L << bit)) != 0;
  }

  /** Copies bits {@code [0, maxExclusive)} into a {@link BitSet} snapshot. */
  public BitSet snapshot(int maxExclusive) {
    int words = (maxExclusive + 63) >>> 6;
    long[] out = new long[words];
    AtomicLongArray[] p = pages;
    for (int w = 0; w < words; w++) {
      int pi = w / WORDS_PER_PAGE;
      if (pi >= p.length) {
        break;
      }
      AtomicLongArray page = p[pi];
      if (page != null) {
        out[w] = page.get(w % WORDS_PER_PAGE);
      }
    }
    if (words > 0 && (maxExclusive & 63) != 0) {
      out[words - 1] &= (1L << maxExclusive) - 1;
    }
    return BitSet.valueOf(out);
  }

  /** ORs bits {@code [0, maxExclusive)} into {@code out}, a word at a time. */
  public void orInto(BitSet out, int maxExclusive) {
    out.or(snapshot(maxExclusive));
  }

  /** Number of set bits. */
  public int cardinality() {
    int n = 0;
    for (AtomicLongArray page : pages) {
      if (page != null) {
        for (int i = 0; i < WORDS_PER_PAGE; i++) {
          n += Long.bitCount(page.get(i));
        }
      }
    }
    return n;
  }

  /** Estimated heap footprint in bytes: this object, its directory and every allocated page. */
  public long estimatedBytes() {
    AtomicLongArray[] p = pages;
    long bytes = 16 + 16 + 4L * p.length;
    for (AtomicLongArray page : p) {
      if (page != null) {
        bytes += PAGE_BYTES;
      }
    }
    return bytes;
  }

  private AtomicLongArray page(int bit) {
    if (bit < 0) {
      return null;
    }
    AtomicLongArray[] p = pages;
    int pi = (bit >>> 6) / WORDS_PER_PAGE;
    return pi < p.length ? p[pi] : null;
  }

  private AtomicLongArray pageForWrite(int pageIndex) {
    AtomicLongArray[] p = pages;
    if (pageIndex < p.length && p[pageIndex] != null) {
      return p[pageIndex];
    }
    synchronized (this) {
      p = pages;
      if (pageIndex >= p.length) {
        p = java.util.Arrays.copyOf(p, Math.max(pageIndex + 1, p.length * 2));
      } else if (p[pageIndex] != null) {
        return p[pageIndex];
      } else {
        p = p.clone(); // never mutate a published directory in place
      }
      AtomicLongArray page = new AtomicLongArray(WORDS_PER_PAGE);
      p[pageIndex] = page;
      pages = p; // volatile write publishes the directory and the new page
      return page;
    }
  }
}
