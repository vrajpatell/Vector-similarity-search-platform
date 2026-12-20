package io.vse.util;

import io.vse.core.ScoredDoc;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A priority queue of (node, score) pairs packed into a single {@code long}: the high 32 bits hold
 * a sortable representation of the score and the low 32 bits the (inverted) node id. Packing
 * avoids object allocation per candidate and makes comparisons a single primitive compare, which
 * matters because graph search pushes thousands of candidates per query.
 *
 * <p>A min-queue keeps the best results seen so far (the worst is on top, ready to be evicted); a
 * max-queue holds candidates to explore (the most promising on top).
 */
public final class NeighborQueue {

  private final LongHeap heap;
  private final boolean maxHeap;

  public NeighborQueue(int initialSize, boolean maxHeap) {
    this.heap = new LongHeap(initialSize);
    this.maxHeap = maxHeap;
  }

  public void add(int node, float score) {
    heap.push(encode(node, score));
  }

  /**
   * Min-queue only: adds the pair if fewer than {@code maxSize} elements are held, or if it beats
   * the current worst element, which is then evicted.
   *
   * @return true if the pair was retained
   */
  public boolean insertWithOverflow(int node, float score, int maxSize) {
    if (maxHeap) {
      throw new IllegalStateException("insertWithOverflow is only supported on min queues");
    }
    long encoded = encode(node, score);
    if (heap.size() < maxSize) {
      heap.push(encoded);
      return true;
    }
    if (encoded > heap.top()) {
      heap.replaceTop(encoded);
      return true;
    }
    return false;
  }

  public int size() {
    return heap.size();
  }

  public boolean isEmpty() {
    return heap.size() == 0;
  }

  public int topNode() {
    return decodeNode(unwrap(heap.top()));
  }

  public float topScore() {
    return decodeScore(unwrap(heap.top()));
  }

  /** Removes the top element and returns its node id. */
  public int pop() {
    return decodeNode(unwrap(heap.pop()));
  }

  public void clear() {
    heap.clear();
  }

  /** Drains the queue into a list sorted by descending score. */
  public List<ScoredDoc> drainDescending() {
    List<ScoredDoc> out = new ArrayList<>(heap.size());
    while (heap.size() > 0) {
      long e = unwrap(heap.pop());
      out.add(new ScoredDoc(decodeNode(e), decodeScore(e)));
    }
    if (!maxHeap) {
      Collections.reverse(out);
    }
    return out;
  }

  private long encode(int node, float score) {
    long e = ((long) sortableInt(score) << 32) | (~node & 0xFFFFFFFFL);
    return maxHeap ? ~e : e;
  }

  private long unwrap(long stored) {
    return maxHeap ? ~stored : stored;
  }

  private static int decodeNode(long e) {
    return ~(int) e;
  }

  private static float decodeScore(long e) {
    return sortableIntToFloat((int) (e >> 32));
  }

  /** Maps a float onto an int whose signed ordering matches the float ordering. */
  static int sortableInt(float f) {
    int bits = Float.floatToIntBits(f);
    return bits ^ ((bits >> 31) & 0x7fffffff);
  }

  static float sortableIntToFloat(int i) {
    return Float.intBitsToFloat(i ^ ((i >> 31) & 0x7fffffff));
  }
}
