package io.vse.util;

import java.util.Arrays;

/** A growable binary min-heap of primitive longs. No boxing, no comparator indirection. */
public final class LongHeap {

  private long[] heap;
  private int size;

  public LongHeap(int initialCapacity) {
    heap = new long[Math.max(1, initialCapacity)];
  }

  public void push(long value) {
    if (size == heap.length) {
      heap = Arrays.copyOf(heap, size * 2);
    }
    heap[size] = value;
    upHeap(size);
    size++;
  }

  public long top() {
    if (size == 0) {
      throw new IllegalStateException("heap is empty");
    }
    return heap[0];
  }

  public long pop() {
    long result = top();
    size--;
    if (size > 0) {
      heap[0] = heap[size];
      downHeap(0);
    }
    return result;
  }

  /** Replaces the minimum with {@code value}; cheaper than pop + push. */
  public void replaceTop(long value) {
    top();
    heap[0] = value;
    downHeap(0);
  }

  public int size() {
    return size;
  }

  public void clear() {
    size = 0;
  }

  /** Raw access to the heap array, in heap order (not sorted). */
  public long get(int i) {
    return heap[i];
  }

  private void upHeap(int i) {
    long v = heap[i];
    while (i > 0) {
      int parent = (i - 1) >>> 1;
      if (heap[parent] <= v) {
        break;
      }
      heap[i] = heap[parent];
      i = parent;
    }
    heap[i] = v;
  }

  private void downHeap(int i) {
    long v = heap[i];
    int half = size >>> 1;
    while (i < half) {
      int child = 2 * i + 1;
      int right = child + 1;
      if (right < size && heap[right] < heap[child]) {
        child = right;
      }
      if (v <= heap[child]) {
        break;
      }
      heap[i] = heap[child];
      i = child;
    }
    heap[i] = v;
  }
}
