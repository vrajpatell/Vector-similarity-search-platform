package io.vse.util;

import java.util.BitSet;

/**
 * The set of document ordinals that carry one metadata value, stored in whichever of three
 * representations is smallest for it:
 *
 * <ul>
 *   <li><b>single</b>: one ordinal held inline, no array at all. Unique identifiers, timestamps
 *       and most prices end here, so high-cardinality fields cost about one small object per value.
 *   <li><b>sparse</b>: an unsorted {@code int[]} that grows by 1.5x. Ordinals may arrive in any
 *       order (bulk indexing applies documents in parallel), so it is never kept sorted.
 *   <li><b>dense</b>: a {@link ConcurrentBitSet} of 64K-bit pages, lock-free to write.
 * </ul>
 *
 * <p>A list is promoted from sparse to dense once the array would take more memory than the bit
 * pages covering the same ordinal range: {@code 4 bytes x capacity > 8 KiB x pages spanned}. That
 * keeps every value within a small constant factor of its cheapest form. Compressed bitmaps
 * (Roaring-style containers) would help only between those two regimes, where the sparse array
 * already costs at most twice a full page; they are not used.
 *
 * <p>Thread safety: writes to a single or sparse list take the list's monitor; promotion happens
 * under the same monitor and publishes the bit set through a volatile field, after copying every
 * ordinal into it. A writer that saw the list as sparse re-checks under the monitor, so no
 * concurrent add can land in an array that has already been copied. Once dense, writers and
 * readers never lock.
 */
public final class PostingList {

  private static final int PAGE_BITS = ConcurrentBitSet.WORDS_PER_PAGE * 64;
  private static final int PAGE_BYTES = ConcurrentBitSet.PAGE_BYTES;

  private volatile ConcurrentBitSet dense;
  private int first = -1;
  private int[] more; // ordinals after the first, unsorted
  private int size;
  private int minOrd = Integer.MAX_VALUE;
  private int maxOrd = -1;

  /**
   * Adds an ordinal. Adding the ordinal that was added last is a no-op; adding an older one again
   * is allowed and only wastes a slot (the engine never does it: ordinals are append-only).
   */
  public void add(int ord) {
    if (ord < 0) {
      throw new IllegalArgumentException("negative ordinal " + ord);
    }
    ConcurrentBitSet d = dense;
    if (d != null) {
      d.set(ord);
      return;
    }
    synchronized (this) {
      d = dense;
      if (d != null) {
        d.set(ord);
        return;
      }
      if (size > 0 && (size == 1 ? first : more[size - 2]) == ord) {
        return; // the same document listing a value twice
      }
      minOrd = Math.min(minOrd, ord);
      maxOrd = Math.max(maxOrd, ord);
      if (size == 0) {
        first = ord;
        size = 1;
        return;
      }
      if (more == null) {
        more = new int[3];
      } else if (size - 1 == more.length) {
        if (shouldPromote(more.length + (more.length >> 1) + 1)) {
          promote(ord);
          return;
        }
        more = java.util.Arrays.copyOf(more, more.length + (more.length >> 1) + 1);
      }
      more[size - 1] = ord;
      size++;
    }
  }

  private boolean shouldPromote(int newCapacity) {
    long pagesSpanned = (long) maxOrd / PAGE_BITS - (long) minOrd / PAGE_BITS + 1;
    return 4L * newCapacity > pagesSpanned * PAGE_BYTES;
  }

  private void promote(int pendingOrd) {
    ConcurrentBitSet bits = new ConcurrentBitSet();
    bits.set(first);
    for (int i = 0; i < size - 1; i++) {
      bits.set(more[i]);
    }
    bits.set(pendingOrd);
    more = null;
    dense = bits; // volatile publication after every ordinal is in
  }

  /** ORs this list's ordinals below {@code maxExclusive} into {@code out}. */
  public void orInto(BitSet out, int maxExclusive) {
    ConcurrentBitSet d = dense;
    if (d != null) {
      d.orInto(out, maxExclusive);
      return;
    }
    synchronized (this) {
      d = dense;
      if (d != null) {
        d.orInto(out, maxExclusive);
        return;
      }
      if (size > 0 && first < maxExclusive) {
        out.set(first);
      }
      for (int i = 0; i < size - 1; i++) {
        if (more[i] < maxExclusive) {
          out.set(more[i]);
        }
      }
    }
  }

  /** Number of ordinals held (a dense list counts its set bits). */
  public int size() {
    ConcurrentBitSet d = dense;
    if (d != null) {
      return d.cardinality();
    }
    synchronized (this) {
      return dense != null ? dense.cardinality() : size;
    }
  }

  public boolean contains(int ord) {
    ConcurrentBitSet d = dense;
    if (d != null) {
      return d.get(ord);
    }
    synchronized (this) {
      if (dense != null) {
        return dense.get(ord);
      }
      if (size > 0 && first == ord) {
        return true;
      }
      for (int i = 0; i < size - 1; i++) {
        if (more[i] == ord) {
          return true;
        }
      }
      return false;
    }
  }

  /** The representation this list currently uses. */
  public Kind kind() {
    if (dense != null) {
      return Kind.DENSE;
    }
    synchronized (this) {
      return dense != null ? Kind.DENSE : size <= 1 ? Kind.SINGLE : Kind.SPARSE;
    }
  }

  /** Estimated heap footprint in bytes (object headers included, compressed oops assumed). */
  public long estimatedBytes() {
    ConcurrentBitSet d = dense;
    if (d != null) {
      return 40 + d.estimatedBytes();
    }
    synchronized (this) {
      return 40 + (more == null ? 0 : 16 + 4L * more.length);
    }
  }

  public enum Kind { SINGLE, SPARSE, DENSE }
}
