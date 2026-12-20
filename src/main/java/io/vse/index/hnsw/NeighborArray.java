package io.vse.index.hnsw;

import java.util.Arrays;

/**
 * The adjacency list of one node on one layer, with the similarity of each neighbour to the
 * owning node cached so pruning never has to recompute it. Guarded by its own monitor: writers
 * synchronize to add or prune, readers synchronize to copy the current list.
 */
final class NeighborArray {

  int[] nodes;
  float[] scores;
  int size;

  NeighborArray(int capacity) {
    nodes = new int[capacity];
    scores = new float[capacity];
  }

  /** Caller must hold the monitor. */
  void add(int node, float score) {
    if (size == nodes.length) {
      nodes = Arrays.copyOf(nodes, size * 2);
      scores = Arrays.copyOf(scores, size * 2);
    }
    nodes[size] = node;
    scores[size] = score;
    size++;
  }

  /** Copies the neighbour ids into {@code buffer}; returns the count. */
  synchronized int copyTo(int[] buffer) {
    System.arraycopy(nodes, 0, buffer, 0, size);
    return size;
  }

  synchronized int sizeSync() {
    return size;
  }
}
