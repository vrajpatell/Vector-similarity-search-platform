package io.vse.index;

import io.vse.core.ScoredDoc;
import io.vse.core.TopDocs;
import io.vse.core.VectorSimilarity;
import io.vse.util.NeighborQueue;
import java.util.BitSet;
import java.util.List;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

/**
 * Brute force top-k. Used as the flat index, as ground truth for benchmarks and as the fallback
 * path for highly selective filters, where scanning the few matching documents beats walking a
 * graph that is mostly made of non-matching nodes.
 */
public final class ExactSearch {

  /** Below this many candidates a single thread is faster than fork/join overhead. */
  static final int PARALLEL_THRESHOLD = 32_768;
  private static final int CHUNK = 8_192;

  private ExactSearch() {}

  public static TopDocs search(float[] query, int k, int maxOrd, IntFunction<float[]> vectors,
                               VectorSimilarity similarity, BitSet filter, String strategy) {
    int candidates = filter == null ? maxOrd : filter.cardinality();
    if (candidates == 0 || k <= 0) {
      return TopDocs.empty(strategy);
    }
    List<ScoredDoc> hits;
    if (candidates < PARALLEL_THRESHOLD) {
      NeighborQueue q = new NeighborQueue(k, false);
      long visited = scan(query, k, 0, maxOrd, vectors, similarity, filter, q);
      return new TopDocs(q.drainDescending(), visited, strategy);
    }
    int chunks = (maxOrd + CHUNK - 1) / CHUNK;
    List<List<ScoredDoc>> partial = IntStream.range(0, chunks).parallel().mapToObj(c -> {
      NeighborQueue q = new NeighborQueue(k, false);
      scan(query, k, c * CHUNK, Math.min(maxOrd, (c + 1) * CHUNK), vectors, similarity, filter, q);
      return q.drainDescending();
    }).toList();
    NeighborQueue merged = new NeighborQueue(k, false);
    for (List<ScoredDoc> p : partial) {
      for (ScoredDoc d : p) {
        merged.insertWithOverflow(d.ord(), d.score(), k);
      }
    }
    hits = merged.drainDescending();
    return new TopDocs(hits, candidates, strategy + "(parallel)");
  }

  private static long scan(float[] query, int k, int from, int to, IntFunction<float[]> vectors,
                           VectorSimilarity similarity, BitSet filter, NeighborQueue q) {
    long visited = 0;
    if (filter != null) {
      for (int ord = filter.nextSetBit(from); ord >= 0 && ord < to; ord = filter.nextSetBit(ord + 1)) {
        float[] v = vectors.apply(ord);
        if (v != null) {
          q.insertWithOverflow(ord, similarity.compare(query, v), k);
          visited++;
        }
      }
    } else {
      for (int ord = from; ord < to; ord++) {
        float[] v = vectors.apply(ord);
        if (v != null) {
          q.insertWithOverflow(ord, similarity.compare(query, v), k);
          visited++;
        }
      }
    }
    return visited;
  }

  /** Convenience for tests/benchmarks: exact search over an in-memory array of raw vectors. */
  public static List<ScoredDoc> groundTruth(float[][] base, float[] query, int k,
                                            VectorSimilarity similarity) {
    float[][] prepared = new float[base.length][];
    for (int i = 0; i < base.length; i++) {
      prepared[i] = similarity.prepare(base[i]);
    }
    return search(similarity.prepare(query), k, base.length, i -> prepared[i], similarity, null,
        "exact").hits();
  }

  /** Recall of {@code found} against {@code truth}, by ordinal. */
  public static double recall(List<ScoredDoc> found, List<ScoredDoc> truth) {
    if (truth.isEmpty()) {
      return 1.0;
    }
    BitSet t = new BitSet();
    for (ScoredDoc d : truth) {
      t.set(d.ord());
    }
    int hit = 0;
    for (ScoredDoc d : found) {
      if (t.get(d.ord())) {
        hit++;
      }
    }
    return hit / (double) truth.size();
  }
}
