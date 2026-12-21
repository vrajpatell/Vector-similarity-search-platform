package io.vse.index.hnsw;

import io.vse.core.FilterStrategy;
import io.vse.core.IndexStats;
import io.vse.core.ScoredDoc;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorIndex;
import io.vse.core.VectorSimilarity;
import io.vse.index.ExactSearch;
import io.vse.util.IntHashSet;
import io.vse.util.NeighborQueue;
import io.vse.util.PagedArray;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hierarchical Navigable Small World graph (Malkov &amp; Yashunin, 2016) with:
 *
 * <ul>
 *   <li><b>Lock-striped concurrent construction.</b> Every adjacency list has its own monitor and
 *       no thread ever holds two monitors at once, so inserts proceed in parallel without
 *       deadlock risk. The entry point is a volatile immutable record swapped under a small lock.
 *   <li><b>Diversity heuristic</b> neighbour selection (Algorithm 4 of the paper) on insert and
 *       when pruning overfull lists, which keeps long range links alive on clustered data.
 *   <li><b>Filter aware search</b> with three strategies (see {@link FilterStrategy}) and an
 *       adaptive planner that picks one from filter selectivity, plus a visit budget that bails
 *       out to exact search when traversal would cost more than a scan of the filtered set.
 * </ul>
 */
public final class HnswIndex implements VectorIndex {

  private final int dims;
  private final VectorSimilarity similarity;
  private final HnswConfig config;
  private final int maxConn;
  private final int maxConn0;
  private final double levelMultiplier;

  private final PagedArray<float[]> vectors = new PagedArray<>();
  private final PagedArray<Node> nodes = new PagedArray<>();
  private final AtomicInteger maxOrd = new AtomicInteger();
  private final AtomicInteger count = new AtomicInteger();

  // Sample the nearest neighbour already scored by construction. No extra distance calls or
  // data-dependent metadata in snapshots. A single volatile read gives queries a coherent plan.
  private enum Shape { UNKNOWN, TIGHT, DIFFUSE }
  private volatile Shape shape = Shape.UNKNOWN;
  private int samples;
  private double excess;

  private synchronized void sampleShape(int size, float nearest) {
    // Approximate nearest cosine among size random unit vectors from the spherical cap tail.
    // Measure how much of the remaining gap to 1 the observed neighbour closes.
    double baseline = Math.sqrt(-Math.expm1(-2.0 * Math.log(size) / (dims - 1)));
    double observed = (2.0 * nearest - 1.0 - baseline) / (1.0 - baseline);
    samples = Math.min(128, samples + 1);
    excess += (observed - excess) / samples;
    if (samples >= 32) {
      shape = excess < 0.04 ? Shape.DIFFUSE : excess > 0.55 ? Shape.TIGHT : Shape.UNKNOWN;
    }
  }

  private final Object entryLock = new Object();
  private volatile Entry entry;

  private record Entry(int node, int level) {}

  private static final class Node {
    final NeighborArray[] layers;

    Node(int level, int maxConn, int maxConn0) {
      layers = new NeighborArray[level + 1];
      layers[0] = new NeighborArray(maxConn0 + 1);
      for (int l = 1; l <= level; l++) {
        layers[l] = new NeighborArray(maxConn + 1);
      }
    }

    int level() {
      return layers.length - 1;
    }
  }

  /**
   * Observer of a search's traversal, for visualization and debugging. Never set on the hot
   * path: {@link #search(float[], int, SearchParams, BitSet)} passes none.
   */
  public interface SearchTrace {
    /**
     * @param scored false when the node was only hopped through (two-hop traversal) without
     *     computing its similarity
     */
    void visit(int node, int layer, boolean scored);
  }

  /** Mutable per-search counters. */
  private static final class Stats {
    long visited;
    boolean budgetExceeded;
    SearchTrace trace;

    void scored(int node, int layer) {
      visited++;
      if (trace != null) {
        trace.visit(node, layer, true);
      }
    }
  }

  private final java.util.function.DoubleSupplier levelRandom;

  public HnswIndex(int dims, VectorSimilarity similarity, HnswConfig config) {
    this(dims, similarity, config, () -> ThreadLocalRandom.current().nextDouble());
  }

  /** Supply a seeded random source for reproducible, single-threaded graph visualizations. */
  public HnswIndex(int dims, VectorSimilarity similarity, HnswConfig config,
                   java.util.function.DoubleSupplier levelRandom) {
    this.levelRandom = java.util.Objects.requireNonNull(levelRandom);
    if (dims <= 0) {
      throw new IllegalArgumentException("dims must be > 0");
    }
    this.dims = dims;
    this.similarity = similarity;
    this.config = config;
    this.maxConn = config.m();
    this.maxConn0 = config.m() * 2;
    this.levelMultiplier = 1.0 / Math.log(config.m());
  }

  public HnswConfig config() {
    return config;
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

  // ---------------------------------------------------------------------------------------------
  // Construction
  // ---------------------------------------------------------------------------------------------

  @Override
  public void add(int ord, float[] vector) {
    float[] v = similarity.prepare(checkDims(vector));
    int level = randomLevel();
    Node node = new Node(level, maxConn, maxConn0);
    synchronized (node.layers[0]) {
      // claim the ordinal; the monitor also orders the vector write before publication
      if (nodes.get(ord) != null) {
        throw new IllegalArgumentException("ordinal " + ord + " already indexed");
      }
      vectors.set(ord, v);
      nodes.set(ord, node);
    }
    maxOrd.accumulateAndGet(ord + 1, Math::max);

    Entry ep = entry;
    if (ep == null) {
      synchronized (entryLock) {
        if (entry == null) {
          entry = new Entry(ord, level);
          count.incrementAndGet();
          return;
        }
        ep = entry;
      }
    }

    // Phase 1: greedy descent through the layers above the new node's top layer.
    int cur = ep.node();
    float curScore = similarity.compare(v, vectors.get(cur));
    int[] buffer = new int[maxConn0 + 2];
    for (int lc = ep.level(); lc > level; lc--) {
      boolean changed = true;
      while (changed) {
        changed = false;
        int n = nodes.get(cur).layers[lc].copyTo(buffer);
        for (int i = 0; i < n; i++) {
          int cand = buffer[i];
          float s = similarity.compare(v, vectors.get(cand));
          if (s > curScore) {
            curScore = s;
            cur = cand;
            changed = true;
          }
        }
      }
    }

    // Phase 2: on each layer the node lives on, find candidates, select diverse neighbours and
    // create bidirectional links.
    float nearest = Float.NaN;
    int[] entryPoints = {cur};
    int epCount = 1;
    for (int lc = Math.min(level, ep.level()); lc >= 0; lc--) {
      IntHashSet visited = new IntHashSet(config.efConstruction() * 4);
      NeighborQueue results = searchLayer(v, entryPoints, epCount, config.efConstruction(), lc,
          null, false, visited, new Stats(), Long.MAX_VALUE, buffer);
      List<ScoredDoc> candidates = results.drainDescending();
      if (lc == 0 && !candidates.isEmpty()) {
        nearest = candidates.get(0).score();
      }
      int maxC = lc == 0 ? maxConn0 : maxConn;
      List<ScoredDoc> selected = selectDiverse(candidates, maxC, ord);

      for (ScoredDoc s : selected) {
        // Forward links go through the same add-and-prune path as back links: concurrent
        // inserts may already have linked into this node's list, so a plain append could
        // overflow it past maxC.
        link(ord, s.ord(), s.score(), lc, maxC);
        link(s.ord(), ord, s.score(), lc, maxC);
      }

      entryPoints = new int[candidates.size()];
      epCount = 0;
      for (ScoredDoc c : candidates) {
        entryPoints[epCount++] = c.ord();
      }
    }

    int size = count.incrementAndGet();
    if (size >= 512 && (size & 15) == 0 && dims >= 32 && similarity == VectorSimilarity.COSINE
        && config.exactCostRatio() == HnswConfig.DEFAULT.exactCostRatio() && Float.isFinite(nearest)) {
      sampleShape(size, nearest);
    }
    if (level > ep.level()) {
      synchronized (entryLock) {
        if (level > entry.level()) {
          entry = new Entry(ord, level);
        }
      }
    }
  }

  private int randomLevel() {
    double r = levelRandom.getAsDouble();
    int level = (int) Math.floor(-Math.log(1.0 - r) * levelMultiplier);
    return Math.min(level, 24);
  }

  /** Adds the back link {@code owner -> newNode}, pruning the owner's list if it overflows. */
  private void link(int owner, int newNode, float score, int level, int maxC) {
    NeighborArray na = nodes.get(owner).layers[level];
    synchronized (na) {
      for (int i = 0; i < na.size; i++) {
        if (na.nodes[i] == newNode) {
          return; // two concurrent inserts selected each other; the link already exists
        }
      }
      na.add(newNode, score);
      if (na.size <= maxC) {
        return;
      }
      List<ScoredDoc> current = new ArrayList<>(na.size);
      for (int i = 0; i < na.size; i++) {
        current.add(new ScoredDoc(na.nodes[i], na.scores[i]));
      }
      current.sort(null);
      List<ScoredDoc> kept = selectDiverse(current, maxC, owner);
      na.size = 0;
      for (ScoredDoc s : kept) {
        na.add(s.ord(), s.score());
      }
    }
  }

  /**
   * HNSW heuristic: walk candidates from closest to farthest and keep a candidate only if it is
   * closer to the base node than to every neighbour kept so far. This favours neighbours in
   * different directions, preserving navigability across clusters.
   *
   * @param candidates sorted by descending similarity to the base node
   */
  private List<ScoredDoc> selectDiverse(List<ScoredDoc> candidates, int maxC, int self) {
    List<ScoredDoc> selected = new ArrayList<>(maxC);
    List<float[]> selectedVectors = new ArrayList<>(maxC);
    for (ScoredDoc c : candidates) {
      if (c.ord() == self) {
        continue;
      }
      float[] cv = vectors.get(c.ord());
      boolean diverse = true;
      for (float[] sv : selectedVectors) {
        if (similarity.compare(cv, sv) > c.score()) {
          diverse = false;
          break;
        }
      }
      if (diverse) {
        selected.add(c);
        selectedVectors.add(cv);
        if (selected.size() >= maxC) {
          break;
        }
      }
    }
    return selected;
  }

  // ---------------------------------------------------------------------------------------------
  // Search
  // ---------------------------------------------------------------------------------------------

  @Override
  public TopDocs search(float[] query, int k, SearchParams params, BitSet filter) {
    return search(query, k, params, filter, null);
  }

  /** Same as {@link #search(float[], int, SearchParams, BitSet)}, reporting every node visited. */
  public TopDocs search(float[] query, int k, SearchParams params, BitSet filter,
                        SearchTrace trace) {
    float[] q = similarity.prepare(checkDims(query));
    Entry ep = entry;
    if (ep == null || k <= 0) {
      return TopDocs.empty("hnsw");
    }
    int ef = Math.max(k, params.numCandidates());
    int n = count.get();

    FilterStrategy strategy = FilterStrategy.FILTERED_TRAVERSAL;
    long visitBudget = Long.MAX_VALUE;
    int matching = n;
    boolean expand = false;
    boolean shortWalk = false;
    if (filter != null) {
      matching = filter.cardinality();
      if (matching == 0) {
        return TopDocs.empty("hnsw(filter matches nothing)");
      }
      Shape observed = shape;
      strategy = plan(params.filterStrategy(), matching, n, ef, observed);
      // Only shorten a two-hop walk in the band that used to be scanned exactly.
      // A weak kth hit below triggers that original scan (e.g. a filter outside the cluster).
      if (observed == Shape.TIGHT && params.filterStrategy() == FilterStrategy.AUTO
          && strategy == FilterStrategy.TWO_HOP && matching <= scanBudget(ef) && k <= ef / 2) {
        ef = Math.max(2 * k, ef / 4);
        shortWalk = true;
      }
      expand = observed == Shape.DIFFUSE && params.filterStrategy() == FilterStrategy.AUTO;
      if (strategy == FilterStrategy.EXACT) {
        return ExactSearch.search(q, k, maxOrd.get(), vectors::get, similarity, filter,
            "exact(filter=" + matching + ")");
      }
      // Lucene's trick: never spend more distance computations than a scan of the filter would.
      visitBudget = params.filterStrategy() == FilterStrategy.AUTO ? matching : Long.MAX_VALUE;
    }

    Stats stats = new Stats();
    stats.trace = trace;
    int[] buffer = new int[maxConn0 + 2];
    int cur = ep.node();
    float curScore = similarity.compare(q, vectors.get(cur));
    stats.scored(cur, ep.level());
    for (int lc = ep.level(); lc > 0; lc--) {
      boolean changed = true;
      while (changed) {
        changed = false;
        int cnt = nodes.get(cur).layers[lc].copyTo(buffer);
        for (int i = 0; i < cnt; i++) {
          float s = similarity.compare(q, vectors.get(buffer[i]));
          stats.scored(buffer[i], lc);
          if (s > curScore) {
            curScore = s;
            cur = buffer[i];
            changed = true;
          }
        }
      }
    }

    boolean twoHop = filter != null && strategy == FilterStrategy.TWO_HOP;
    int[] seeds = {cur};
    int seedCount = 1;
    if (expand) {
      // Above the scan budget, widen the beam and give disconnected filter regions a way in.
      // Keep the best greedy entry, skip sparse ordinals, and deduplicate inside searchLayer.
      if (ef < 1_000) {
        ef = Math.min(matching, Math.min(1_000, 4 * ef));
      }
      seeds = new int[5];
      seeds[0] = cur;
      int end = maxOrd.get();
      for (int i = 0; i < 4; i++) {
        int ord = filter.nextSetBit((int) (i * (long) end / 4));
        if (ord >= 0 && ord < end && nodes.get(ord) != null) {
          seeds[seedCount++] = ord;
        }
      }
    }
    NeighborQueue results = searchLayer(q, seeds, seedCount, ef, 0, filter, twoHop,
        new IntHashSet(ef * 8), stats, visitBudget, buffer);

    String name = filter == null ? "hnsw" : "hnsw(" + strategy.name().toLowerCase() + ")";
    // A filtered traversal can strand itself in a region with no matching nodes (two-hop
    // especially, when the query is far from everything that passes). The planner promised k
    // results, so under AUTO a short result set falls back to a scan, like an exhausted budget.
    boolean shortOfK = filter != null && params.filterStrategy() == FilterStrategy.AUTO
        && results.size() < Math.min(k, matching);
    while (results.size() > k) {
      results.pop();
    }
    // Cosine scores are (1 + cosine) / 2. Require a raw cosine of at least 0.6.
    boolean weakMatch = shortWalk && (results.isEmpty() || results.topScore() < 0.8f);
    if (stats.budgetExceeded || shortOfK || weakMatch) {
      TopDocs exact = ExactSearch.search(q, k, maxOrd.get(), vectors::get, similarity, filter,
          name + "->exact");
      return new TopDocs(exact.hits(), exact.visited() + stats.visited, exact.strategy());
    }
    return new TopDocs(results.drainDescending(), stats.visited, name);
  }

  /** AUTO estimates graph cost from the match count and observed cosine neighbourhoods. */
  public FilterStrategy plan(FilterStrategy requested, int matching, int total, int ef) {
    return plan(requested, matching, total, ef, shape);
  }

  private double scanBudget(int ef) {
    return config.exactCostRatio() * ef * (double) config.m();
  }

  private FilterStrategy plan(FilterStrategy requested, int matching, int total, int ef,
                              Shape observed) {
    if (requested != FilterStrategy.AUTO) {
      return requested;
    }
    double selectivity = matching / (double) Math.max(1, total);
    double exactBudget = scanBudget(ef);
    if (observed == Shape.TIGHT && selectivity < config.twoHopSelectivity()) {
      // Short graph walks beat a medium scan for tightly packed neighbours.
      exactBudget *= 0.5;
    } else if (observed == Shape.DIFFUSE) {
      // Traversal lacks a useful gradient. Bound the additional scan work, even at large ef.
      exactBudget = Math.max(exactBudget, Math.min(65_536, 10 * exactBudget));
    }
    if (matching <= ef || selectivity < config.exactSelectivity() || matching <= exactBudget) {
      return FilterStrategy.EXACT;
    }
    if (selectivity < config.twoHopSelectivity()) {
      return FilterStrategy.TWO_HOP;
    }
    return FilterStrategy.FILTERED_TRAVERSAL;
  }

  /**
   * Best-first search of one layer.
   *
   * @param accept optional filter; only accepted nodes enter the result queue
   * @param twoHop if true, nodes rejected by the filter are not scored; their neighbours are
   *     explored instead (ACORN-1)
   * @return a min-queue holding up to {@code ef} best accepted nodes
   */
  private NeighborQueue searchLayer(float[] q, int[] entryPoints, int epCount, int ef, int level,
                                    BitSet accept, boolean twoHop, IntHashSet visited,
                                    Stats stats, long visitBudget, int[] buffer) {
    NeighborQueue candidates = new NeighborQueue(ef * 2, true);
    NeighborQueue results = new NeighborQueue(ef + 1, false);
    float minAccepted = Float.NEGATIVE_INFINITY;

    for (int i = 0; i < epCount; i++) {
      int ep = entryPoints[i];
      if (!visited.add(ep)) {
        continue;
      }
      float s = similarity.compare(q, vectors.get(ep));
      stats.scored(ep, level);
      candidates.add(ep, s);
      if (accept == null || accept.get(ep)) {
        results.insertWithOverflow(ep, s, ef);
      }
    }
    if (results.size() >= ef) {
      minAccepted = results.topScore();
    }

    int[] hopBuffer = twoHop ? new int[maxConn0 + 2] : null;
    while (!candidates.isEmpty()) {
      if (candidates.topScore() < minAccepted) {
        break;
      }
      if (stats.visited > visitBudget) {
        stats.budgetExceeded = true;
        break;
      }
      int c = candidates.pop();
      Node cn = nodes.get(c);
      if (cn.level() < level) {
        continue;
      }
      int cnt = cn.layers[level].copyTo(buffer);
      for (int i = 0; i < cnt; i++) {
        int nb = buffer[i];
        if (twoHop && !accept.get(nb)) {
          // ACORN-1: hop through the rejected node without scoring it.
          if (!visited.add(nb)) {
            continue;
          }
          if (stats.trace != null) {
            stats.trace.visit(nb, level, false);
          }
          int cnt2 = nodes.get(nb).layers[level].copyTo(hopBuffer);
          for (int j = 0; j < cnt2; j++) {
            int nb2 = hopBuffer[j];
            if (accept.get(nb2) && visited.add(nb2)) {
              minAccepted = consider(q, nb2, level, ef, accept, candidates, results, minAccepted,
                  stats);
            }
          }
          continue;
        }
        if (!visited.add(nb)) {
          continue;
        }
        minAccepted = consider(q, nb, level, ef, accept, candidates, results, minAccepted, stats);
      }
    }
    return results;
  }

  private float consider(float[] q, int node, int level, int ef, BitSet accept,
                         NeighborQueue candidates, NeighborQueue results, float minAccepted,
                         Stats stats) {
    float s = similarity.compare(q, vectors.get(node));
    stats.scored(node, level);
    if (s > minAccepted) {
      candidates.add(node, s);
      if (accept == null || accept.get(node)) {
        results.insertWithOverflow(node, s, ef);
        if (results.size() >= ef) {
          return results.topScore();
        }
      }
    }
    return minAccepted;
  }

  // ---------------------------------------------------------------------------------------------
  // Introspection
  // ---------------------------------------------------------------------------------------------

  @Override
  public IndexStats stats() {
    int max = maxOrd.get();
    long edges = 0;
    int topLevel = 0;
    for (int i = 0; i < max; i++) {
      Node node = nodes.get(i);
      if (node == null) {
        continue;
      }
      topLevel = Math.max(topLevel, node.level());
      for (NeighborArray na : node.layers) {
        edges += na.sizeSync();
      }
    }
    long raw = (long) count.get() * dims * Float.BYTES;
    long graph = edges * (Integer.BYTES + Float.BYTES) + (long) count.get() * 48;
    return new IndexStats(count.get(), raw, graph, raw + graph,
        "hnsw(m=" + config.m() + ", ef_construction=" + config.efConstruction() + ", levels="
            + (topLevel + 1) + ", avg_degree0=" + String.format("%.1f", avgDegree0()) + ")");
  }

  /** Top layer of a node, or -1 if the ordinal is not indexed. */
  public int level(int ord) {
    Node node = nodes.get(ord);
    return node == null ? -1 : node.level();
  }

  /** A copy of a node's neighbour list on {@code layer} (empty if it has no such layer). */
  public int[] neighbors(int ord, int layer) {
    Node node = nodes.get(ord);
    if (node == null || layer > node.level()) {
      return new int[0];
    }
    int[] buffer = new int[maxConn0 + 2];
    return java.util.Arrays.copyOf(buffer, node.layers[layer].copyTo(buffer));
  }

  /** Largest out-degree on any layer relative to its cap; must never exceed 1.0. */
  public double maxDegreeRatio() {
    int max = maxOrd.get();
    double worst = 0;
    for (int i = 0; i < max; i++) {
      Node node = nodes.get(i);
      if (node == null) {
        continue;
      }
      for (int l = 0; l < node.layers.length; l++) {
        worst = Math.max(worst, node.layers[l].sizeSync() / (double) (l == 0 ? maxConn0 : maxConn));
      }
    }
    return worst;
  }

  /** Average out-degree on layer 0; a quick health signal for graph quality. */
  public double avgDegree0() {
    int max = maxOrd.get();
    long edges = 0;
    int n = 0;
    for (int i = 0; i < max; i++) {
      Node node = nodes.get(i);
      if (node != null) {
        edges += node.layers[0].sizeSync();
        n++;
      }
    }
    return n == 0 ? 0 : edges / (double) n;
  }

  /** Fraction of nodes reachable from the entry point on layer 0 (should be ~1.0). */
  public double connectivity() {
    Entry ep = entry;
    if (ep == null) {
      return 1.0;
    }
    BitSet seen = new BitSet(maxOrd.get());
    int[] stack = new int[Math.max(16, count.get())];
    int sp = 0;
    stack[sp++] = ep.node();
    seen.set(ep.node());
    int[] buffer = new int[maxConn0 + 2];
    int reached = 0;
    while (sp > 0) {
      int c = stack[--sp];
      reached++;
      int cnt = nodes.get(c).layers[0].copyTo(buffer);
      for (int i = 0; i < cnt; i++) {
        if (!seen.get(buffer[i])) {
          seen.set(buffer[i]);
          if (sp == stack.length) {
            stack = java.util.Arrays.copyOf(stack, sp * 2);
          }
          stack[sp++] = buffer[i];
        }
      }
    }
    return reached / (double) Math.max(1, count.get());
  }
}
