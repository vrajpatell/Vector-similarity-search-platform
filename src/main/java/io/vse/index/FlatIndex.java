package io.vse.index;

import io.vse.core.IndexStats;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorIndex;
import io.vse.core.VectorSimilarity;
import io.vse.util.PagedArray;
import java.util.BitSet;
import java.util.concurrent.atomic.AtomicInteger;

/** Exact nearest neighbour search. 100% recall, O(n) per query. */
public final class FlatIndex implements VectorIndex {

  private final int dims;
  private final VectorSimilarity similarity;
  private final PagedArray<float[]> vectors = new PagedArray<>();
  private final AtomicInteger maxOrd = new AtomicInteger();
  private final AtomicInteger count = new AtomicInteger();

  public FlatIndex(int dims, VectorSimilarity similarity) {
    if (dims <= 0) {
      throw new IllegalArgumentException("dims must be > 0");
    }
    this.dims = dims;
    this.similarity = similarity;
  }

  @Override
  public int dims() {
    return dims;
  }

  @Override
  public VectorSimilarity similarity() {
    return similarity;
  }

  @Override
  public void add(int ord, float[] vector) {
    float[] prepared = similarity.prepare(checkDims(vector));
    if (vectors.get(ord) != null) {
      throw new IllegalArgumentException("ordinal " + ord + " already indexed");
    }
    vectors.set(ord, prepared);
    count.incrementAndGet();
    maxOrd.accumulateAndGet(ord + 1, Math::max);
  }

  @Override
  public float[] vector(int ord) {
    return vectors.get(ord);
  }

  @Override
  public TopDocs search(float[] query, int k, SearchParams params, BitSet filter) {
    float[] q = similarity.prepare(checkDims(query));
    return ExactSearch.search(q, k, maxOrd.get(), vectors::get, similarity, filter, "exact");
  }

  @Override
  public int size() {
    return count.get();
  }

  @Override
  public int maxOrd() {
    return maxOrd.get();
  }

  @Override
  public IndexStats stats() {
    long raw = (long) count.get() * dims * Float.BYTES;
    return new IndexStats(count.get(), raw, 0, raw, "flat");
  }
}
