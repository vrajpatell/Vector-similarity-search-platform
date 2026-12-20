package io.vse.index.ivf;

import io.vse.core.IndexStats;
import io.vse.core.ScoredDoc;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorIndex;
import io.vse.core.VectorSimilarity;
import io.vse.core.VectorUtil;
import io.vse.index.ExactSearch;
import io.vse.index.ivf.IvfConfig.Quantization;
import io.vse.quantization.KMeans;
import io.vse.quantization.ProductQuantizer;
import io.vse.quantization.ScalarQuantizer;
import io.vse.util.NeighborQueue;
import io.vse.util.PagedArray;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.IntStream;

/**
 * Inverted file index: k-means partitions the space into {@code nlist} cells, each vector is
 * appended to the posting list of its nearest centroid and a query scans only the {@code nprobe}
 * most promising cells.
 *
 * <p>Posting lists can hold full vectors, or int8 scalar / PQ codes of the residual
 * {@code x - centroid} (scored as {@code q·c + q·r̂}, with {@code q·c} computed once per cell). Quantized scores are only used to pick an oversampled candidate set,
 * which is then rescored with full precision vectors (the same two-phase shape as Elasticsearch's
 * quantized {@code dense_vector} rescoring). Until enough vectors arrive to train k-means the
 * index serves exact results, so it is correct from the first document.
 */
public final class IvfIndex implements VectorIndex {

  private final int dims;
  private final VectorSimilarity similarity;
  private final IvfConfig config;

  private final PagedArray<float[]> vectors = new PagedArray<>();
  private final AtomicInteger maxOrd = new AtomicInteger();
  private final AtomicInteger count = new AtomicInteger();

  /** Readers: add/search. Writer: training (which rewires every posting list). */
  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
  private final Object pendingLock = new Object();
  private int[] pending = new int[1024];
  private int pendingSize;
  private volatile Trained trained;

  private record Trained(float[][] centroids, PostingList[] lists, ScalarQuantizer sq,
                         ProductQuantizer pq) {}

  /** Append-only posting list; codes and reconstruction norms stored flat. */
  private static final class PostingList {
    private final int codeSize;
    private int[] ords = new int[16];
    private byte[] codes;
    private float[] norms = new float[16];
    private int size;

    PostingList(int codeSize) {
      this.codeSize = codeSize;
      this.codes = new byte[16 * codeSize];
    }

    synchronized void add(int ord, byte[] code, float norm) {
      if (size == ords.length) {
        ords = Arrays.copyOf(ords, size * 2);
        norms = Arrays.copyOf(norms, size * 2);
        codes = Arrays.copyOf(codes, size * 2 * codeSize);
      }
      ords[size] = ord;
      norms[size] = norm;
      if (codeSize > 0) {
        System.arraycopy(code, 0, codes, size * codeSize, codeSize);
      }
      size++;
    }

    /** Consistent view; entries below {@code size} are never mutated after being written. */
    synchronized View view() {
      return new View(ords, codes, norms, size);
    }

    synchronized long bytes() {
      return (long) size * (Integer.BYTES + Float.BYTES + codeSize);
    }
  }

  private record View(int[] ords, byte[] codes, float[] norms, int size) {}

  public IvfIndex(int dims, VectorSimilarity similarity, IvfConfig config) {
    if (dims <= 0) {
      throw new IllegalArgumentException("dims must be > 0");
    }
    if (config.quantization() == Quantization.PQ && (config.pqM() <= 0 || config.pqM() > dims)) {
      throw new IllegalArgumentException("pq_m must be in [1, dims]");
    }
    this.dims = dims;
    this.similarity = similarity;
    this.config = config;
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
  public float[] vector(int ord) {
    return vectors.get(ord);
  }

  @Override
  public int size() {
    return count.get();
  }

  @Override
  public int maxOrd() {
    return maxOrd.get();
  }

  public boolean isTrained() {
    return trained != null;
  }

  // ---------------------------------------------------------------------------------------------
  // Indexing
  // ---------------------------------------------------------------------------------------------

  @Override
  public void add(int ord, float[] vector) {
    float[] v = similarity.prepare(checkDims(vector));
    boolean needsTraining = false;
    lock.readLock().lock();
    try {
      if (vectors.get(ord) != null) {
        throw new IllegalArgumentException("ordinal " + ord + " already indexed");
      }
      Trained t = trained;
      if (t == null) {
        synchronized (pendingLock) {
          vectors.set(ord, v);
          if (pendingSize == pending.length) {
            pending = Arrays.copyOf(pending, pendingSize * 2);
          }
          pending[pendingSize++] = ord;
          needsTraining = pendingSize >= config.trainingThreshold();
        }
      } else {
        vectors.set(ord, v);
        assign(t, ord, v);
      }
      count.incrementAndGet();
      maxOrd.accumulateAndGet(ord + 1, Math::max);
    } finally {
      lock.readLock().unlock();
    }
    if (needsTraining) {
      train();
    }
  }

  /** Trains the coarse quantizer (and codebooks) now, using everything buffered so far. */
  public void train() {
    lock.writeLock().lock();
    try {
      if (trained != null || pendingSize == 0) {
        return;
      }
      int[] ords = Arrays.copyOf(pending, pendingSize);
      float[][] sample = sample(ords, 100_000);
      float[][] centroids = KMeans.fit(sample, config.nlist(), config.kmeansIterations(), 42L);
      ScalarQuantizer sq = null;
      ProductQuantizer pq = null;
      int codeSize = 0;
      // Both quantizers encode the residual x - centroid rather than x: residuals are centred
      // and have a far smaller range, so the same 8 bits buy much finer resolution.
      float[][] residuals = null;
      if (config.quantization() != Quantization.NONE) {
        float[][] r = new float[sample.length][];
        IntStream.range(0, sample.length).parallel().forEach(i -> {
          float[] c = centroids[KMeans.nearest(sample[i], centroids)];
          r[i] = subtract(sample[i], c);
        });
        residuals = r;
      }
      switch (config.quantization()) {
        case INT8 -> {
          sq = ScalarQuantizer.train(residuals, ScalarQuantizer.defaultConfidence(dims));
          codeSize = dims;
        }
        case PQ -> {
          pq = ProductQuantizer.train(residuals, config.pqM(), 8, 7L);
          codeSize = config.pqM();
        }
        case NONE -> codeSize = 0;
      }
      PostingList[] lists = new PostingList[centroids.length];
      for (int i = 0; i < lists.length; i++) {
        lists[i] = new PostingList(codeSize);
      }
      Trained t = new Trained(centroids, lists, sq, pq);
      IntStream.range(0, ords.length).parallel().forEach(i -> assign(t, ords[i], vectors.get(ords[i])));
      trained = t;
      pending = new int[0];
      pendingSize = 0;
    } finally {
      lock.writeLock().unlock();
    }
  }

  private float[][] sample(int[] ords, int max) {
    int n = Math.min(ords.length, max);
    int[] chosen = ords.clone();
    SplittableRandom rnd = new SplittableRandom(13);
    for (int i = 0; i < n; i++) { // partial Fisher-Yates
      int j = i + rnd.nextInt(chosen.length - i);
      int tmp = chosen[i];
      chosen[i] = chosen[j];
      chosen[j] = tmp;
    }
    float[][] out = new float[n][];
    for (int i = 0; i < n; i++) {
      out[i] = vectors.get(chosen[i]);
    }
    return out;
  }

  private void assign(Trained t, int ord, float[] v) {
    int list = KMeans.nearest(v, t.centroids());
    switch (config.quantization()) {
      case NONE -> t.lists()[list].add(ord, null, 0f);
      case INT8 -> {
        float[] c = t.centroids()[list];
        byte[] code = t.sq().encode(subtract(v, c));
        float[] recon = t.sq().decode(code);
        for (int d = 0; d < dims; d++) {
          recon[d] += c[d];
        }
        t.lists()[list].add(ord, code, VectorUtil.normSquared(recon));
      }
      case PQ -> {
        float[] c = t.centroids()[list];
        byte[] code = t.pq().encode(subtract(v, c));
        float[] recon = t.pq().decode(code);
        for (int d = 0; d < dims; d++) {
          recon[d] += c[d];
        }
        t.lists()[list].add(ord, code, VectorUtil.normSquared(recon));
      }
    }
  }

  private static float[] subtract(float[] a, float[] b) {
    float[] out = new float[a.length];
    for (int i = 0; i < a.length; i++) {
      out[i] = a[i] - b[i];
    }
    return out;
  }

  // ---------------------------------------------------------------------------------------------
  // Search
  // ---------------------------------------------------------------------------------------------

  @Override
  public TopDocs search(float[] query, int k, SearchParams params, BitSet filter) {
    float[] q = similarity.prepare(checkDims(query));
    if (k <= 0) {
      return TopDocs.empty("ivf");
    }
    lock.readLock().lock();
    try {
      Trained t = trained;
      if (t == null) {
        BitSet buffered;
        synchronized (pendingLock) {
          buffered = new BitSet(maxOrd.get());
          for (int i = 0; i < pendingSize; i++) {
            buffered.set(pending[i]);
          }
        }
        if (filter != null) {
          buffered.and(filter);
        }
        return ExactSearch.search(q, k, maxOrd.get(), vectors::get, similarity, buffered,
            "ivf(untrained)->exact");
      }
      if (filter != null) {
        int matching = filter.cardinality();
        double selectivity = matching / (double) Math.max(1, count.get());
        if (matching <= Math.max(k, params.numCandidates()) || selectivity < 0.01) {
          return ExactSearch.search(q, k, maxOrd.get(), vectors::get, similarity, filter,
              "exact(filter=" + matching + ")");
        }
      }
      TopDocs approx = searchLists(t, q, k, params, filter);
      if (filter != null && approx.hits().size() < k) {
        // probed cells did not contain enough matching docs; correctness beats speed here
        TopDocs exact = ExactSearch.search(q, k, maxOrd.get(), vectors::get, similarity, filter,
            approx.strategy() + "->exact");
        return new TopDocs(exact.hits(), exact.visited() + approx.visited(), exact.strategy());
      }
      return approx;
    } finally {
      lock.readLock().unlock();
    }
  }

  private TopDocs searchLists(Trained t, float[] q, int k, SearchParams params, BitSet filter) {
    float[][] centroids = t.centroids();
    int nprobe = Math.min(centroids.length, params.nprobe() != null ? params.nprobe() : config.nprobe());

    NeighborQueue probe = new NeighborQueue(nprobe, false);
    float[] centroidDot = new float[centroids.length];
    for (int j = 0; j < centroids.length; j++) {
      centroidDot[j] = VectorUtil.dot(q, centroids[j]);
      // rank cells by L2 distance to the query (k-means cells are Voronoi cells under L2)
      probe.insertWithOverflow(j, -VectorUtil.squareDistance(q, centroids[j]), nprobe);
    }
    int[] probed = new int[probe.size()];
    for (int i = probed.length - 1; i >= 0; i--) {
      probed[i] = probe.pop();
    }

    Quantization quant = config.quantization();
    float oversample = params.oversample() != null ? params.oversample() : config.oversample();
    int window = quant == Quantization.NONE ? k : Math.max(k, (int) Math.ceil(k * oversample));
    float qSum = VectorUtil.sum(q);
    float qNorm = VectorUtil.normSquared(q);
    float[] table = quant == Quantization.PQ ? t.pq().dotTable(q) : null;
    int pqM = config.pqM();

    NeighborQueue results = new NeighborQueue(window + 1, false);
    long visited = 0;
    for (int list : probed) {
      View view = t.lists()[list].view();
      for (int i = 0; i < view.size(); i++) {
        int ord = view.ords()[i];
        if (filter != null && !filter.get(ord)) {
          continue;
        }
        float score = switch (quant) {
          case NONE -> similarity.compare(q, vectors.get(ord));
          case INT8 -> similarity.fromDot(
              centroidDot[list] + t.sq().dot(q, qSum, view.codes(), i * dims), qNorm,
              view.norms()[i]);
          case PQ -> similarity.fromDot(
              centroidDot[list] + t.pq().adcDot(table, view.codes(), i * pqM), qNorm,
              view.norms()[i]);
        };
        visited++;
        results.insertWithOverflow(ord, score, window);
      }
    }

    String strategy = "ivf(nprobe=" + nprobe + (quant == Quantization.NONE ? "" : ","
        + quant.name().toLowerCase() + ",rescore=" + window) + ")";
    if (quant == Quantization.NONE) {
      return new TopDocs(results.drainDescending(), visited, strategy);
    }
    // Phase 2: exact rescoring of the quantized shortlist.
    List<ScoredDoc> shortlist = results.drainDescending();
    NeighborQueue rescored = new NeighborQueue(k + 1, false);
    for (ScoredDoc d : shortlist) {
      rescored.insertWithOverflow(d.ord(), similarity.compare(q, vectors.get(d.ord())), k);
    }
    return new TopDocs(rescored.drainDescending(), visited + shortlist.size(), strategy);
  }

  @Override
  public IndexStats stats() {
    Trained t = trained;
    long raw = (long) count.get() * dims * Float.BYTES;
    if (t == null) {
      return new IndexStats(count.get(), raw, 0, raw, "ivf(untrained, buffered=" + pendingSize + ")");
    }
    long lists = 0;
    for (PostingList pl : t.lists()) {
      lists += pl.bytes();
    }
    long centroidBytes = (long) t.centroids().length * dims * Float.BYTES;
    long codebooks = t.pq() != null ? t.pq().codebookBytes() : 0;
    long structure = lists + centroidBytes + codebooks;
    // with quantization only codes must be hot; raw floats are touched for the rescore window only
    long hot = config.quantization() == Quantization.NONE ? raw + structure : structure;
    return new IndexStats(count.get(), raw, structure, hot,
        "ivf(nlist=" + t.centroids().length + ", nprobe=" + config.nprobe() + ", quantization="
            + config.quantization().name().toLowerCase()
            + (config.quantization() == Quantization.PQ ? ", pq_m=" + config.pqM() : "") + ")");
  }
}
