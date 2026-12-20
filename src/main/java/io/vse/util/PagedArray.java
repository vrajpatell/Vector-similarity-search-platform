package io.vse.util;

/**
 * An append friendly, concurrently growable array. Elements live in fixed size pages that are
 * never copied once allocated, so a writer filling slot {@code i} can never lose its write to a
 * concurrent resize (only the small page directory is copied on growth).
 *
 * <p>Element writes are plain writes. Readers must obtain a happens-before edge with the writer
 * through some other means (a lock, a volatile publication, ...) before reading a slot; the
 * indices built on top of this class do so by publishing ordinals through synchronized neighbour
 * lists or concurrent maps.
 */
public final class PagedArray<T> {

  private static final int PAGE_BITS = 12;
  private static final int PAGE_SIZE = 1 << PAGE_BITS;
  private static final int PAGE_MASK = PAGE_SIZE - 1;

  private volatile Object[][] pages = new Object[8][];

  @SuppressWarnings("unchecked")
  public T get(int index) {
    if (index < 0) {
      throw new IndexOutOfBoundsException(index);
    }
    Object[][] p = pages;
    int pageIndex = index >>> PAGE_BITS;
    if (pageIndex >= p.length) {
      return null;
    }
    Object[] page = p[pageIndex];
    return page == null ? null : (T) page[index & PAGE_MASK];
  }

  public void set(int index, T value) {
    if (index < 0) {
      throw new IndexOutOfBoundsException(index);
    }
    page(index >>> PAGE_BITS)[index & PAGE_MASK] = value;
  }

  private Object[] page(int pageIndex) {
    Object[][] p = pages;
    if (pageIndex < p.length && p[pageIndex] != null) {
      return p[pageIndex];
    }
    synchronized (this) {
      p = pages;
      if (pageIndex >= p.length) {
        Object[][] grown = new Object[Math.max(pageIndex + 1, p.length * 2)][];
        System.arraycopy(p, 0, grown, 0, p.length);
        p = grown;
      }
      if (p[pageIndex] == null) {
        p[pageIndex] = new Object[PAGE_SIZE];
      }
      pages = p; // volatile write publishes the directory (and the new page)
      return p[pageIndex];
    }
  }
}
