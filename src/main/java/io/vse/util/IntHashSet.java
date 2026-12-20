package io.vse.util;

import java.util.Arrays;

/**
 * Open addressing set of non-negative ints used as the "visited" set during graph search. Its
 * size is proportional to the number of nodes visited, not the size of the graph, so searching a
 * huge graph does not allocate a huge bitmap per query.
 */
public final class IntHashSet {

  private static final int EMPTY = -1;
  private int[] table;
  private int mask;
  private int size;

  public IntHashSet(int expected) {
    int cap = Integer.highestOneBit(Math.max(16, expected * 2 - 1)) << 1;
    table = new int[cap];
    Arrays.fill(table, EMPTY);
    mask = cap - 1;
  }

  /** Adds {@code v}; returns false if it was already present. */
  public boolean add(int v) {
    if (v < 0) {
      throw new IllegalArgumentException("negative value: " + v);
    }
    if ((size + 1) * 2 > table.length) {
      rehash();
    }
    int h = mix(v) & mask;
    while (true) {
      int cur = table[h];
      if (cur == EMPTY) {
        table[h] = v;
        size++;
        return true;
      }
      if (cur == v) {
        return false;
      }
      h = (h + 1) & mask;
    }
  }

  public boolean contains(int v) {
    int h = mix(v) & mask;
    while (true) {
      int cur = table[h];
      if (cur == EMPTY) {
        return false;
      }
      if (cur == v) {
        return true;
      }
      h = (h + 1) & mask;
    }
  }

  public int size() {
    return size;
  }

  private void rehash() {
    int[] old = table;
    table = new int[old.length * 2];
    Arrays.fill(table, EMPTY);
    mask = table.length - 1;
    size = 0;
    for (int v : old) {
      if (v != EMPTY) {
        add(v);
      }
    }
  }

  private static int mix(int v) {
    int h = v * 0x9E3779B9;
    return h ^ (h >>> 16);
  }
}
