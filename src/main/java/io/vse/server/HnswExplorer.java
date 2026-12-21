package io.vse.server;

import com.fasterxml.jackson.databind.JsonNode;
import io.vse.core.FilterStrategy;
import io.vse.core.ScoredDoc;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorSimilarity;
import io.vse.index.ExactSearch;
import io.vse.index.hnsw.HnswConfig;
import io.vse.index.hnsw.HnswIndex;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A small 2-D HNSW graph the UI can draw: build it, then run traced searches to watch which
 * nodes each strategy visits and how the result compares with exact search.
 */
final class HnswExplorer {

  static final int MAX_POINTS = 6_000;

  private record State(HnswIndex index, float[][] points, int[] attr, HnswConfig config) {}

  private final AtomicReference<State> state = new AtomicReference<>();

  private volatile int maxPoints = MAX_POINTS;

  void setMaxPoints(int max) {
    this.maxPoints = Math.min(MAX_POINTS, max);
  }

  Map<String, Object> build(JsonNode req) {
    int n = req.path("n").asInt(Math.min(1_500, maxPoints));
    if (n < 10 || n > maxPoints) {
      throw new IllegalArgumentException("n must be in [10, " + maxPoints + "]");
    }
    int m = req.path("m").asInt(6);
    int efc = req.path("ef_construction").asInt(48);
    int clusters = Math.max(1, Math.min(64, req.path("clusters").asInt(9)));
    double spread = req.path("spread").asDouble(0.05);
    long seed = req.path("seed").asLong(7);
    HnswConfig config = HnswConfig.of(m, efc);

    SplittableRandom rnd = new SplittableRandom(seed);
    double[][] centres = new double[clusters][2];
    for (double[] c : centres) {
      c[0] = 0.1 + 0.8 * rnd.nextDouble();
      c[1] = 0.1 + 0.8 * rnd.nextDouble();
    }
    float[][] points = new float[n][];
    int[] attr = new int[n];
    for (int i = 0; i < n; i++) {
      double x;
      double y;
      if (rnd.nextDouble() < 0.12) { // background noise between clusters
        x = rnd.nextDouble();
        y = rnd.nextDouble();
      } else {
        double[] c = centres[rnd.nextInt(clusters)];
        x = c[0] + spread * rnd.nextGaussian();
        y = c[1] + spread * rnd.nextGaussian();
      }
      points[i] = new float[] {(float) clamp(x), (float) clamp(y)};
      attr[i] = rnd.nextInt(10_000);
    }
    HnswIndex index = new HnswIndex(2, VectorSimilarity.EUCLIDEAN, config, rnd::nextDouble);
    long t0 = System.nanoTime();
    for (int i = 0; i < n; i++) {
      index.add(i, points[i]);
    }
    double buildMs = (System.nanoTime() - t0) / 1e6;
    state.set(new State(index, points, attr, config));

    int[] levels = new int[n];
    int top = 0;
    for (int i = 0; i < n; i++) {
      levels[i] = index.level(i);
      top = Math.max(top, levels[i]);
    }
    List<List<int[]>> edges = new ArrayList<>();
    for (int layer = 0; layer <= top; layer++) {
      List<int[]> layerEdges = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        for (int nb : index.neighbors(i, layer)) {
          if (i < nb || !contains(index.neighbors(nb, layer), i)) {
            layerEdges.add(new int[] {i, nb}); // undirected pairs once; one-way links too
          }
        }
      }
      edges.add(layerEdges);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("n", n);
    out.put("m", m);
    out.put("ef_construction", efc);
    out.put("build_ms", buildMs);
    out.put("points", points);
    out.put("levels", levels);
    out.put("attr", attr); // filter attribute: a point passes filter_fraction f when attr < f * 10000
    out.put("edges", edges);
    out.put("connectivity", index.connectivity());
    out.put("avg_degree0", index.avgDegree0());
    return out;
  }

  Map<String, Object> search(JsonNode req) {
    State s = state.get();
    if (s == null) {
      throw new IllegalStateException("build a graph first (POST /_viz/hnsw/build)");
    }
    float[] q = {(float) req.path("x").asDouble(0.5), (float) req.path("y").asDouble(0.5)};
    int k = Math.max(1, Math.min(100, req.path("k").asInt(10)));
    int ef = Math.max(k, req.path("ef").asInt(32));
    FilterStrategy strategy = req.has("strategy")
        ? FilterStrategy.parse(req.get("strategy").asText()) : FilterStrategy.AUTO;
    BitSet filter = null;
    if (req.hasNonNull("filter_fraction")) {
      double f = req.get("filter_fraction").asDouble();
      if (f < 1.0) {
        filter = new BitSet(s.points().length);
        for (int i = 0; i < s.attr().length; i++) {
          if (s.attr()[i] < f * 10_000) {
            filter.set(i);
          }
        }
      }
    }

    List<int[]> trace = new ArrayList<>();
    TopDocs td = s.index().search(q, k,
        SearchParams.defaults(k).withNumCandidates(ef).withFilterStrategy(strategy), filter,
        (node, layer, scored) -> trace.add(new int[] {node, layer, scored ? 1 : 0}));
    List<ScoredDoc> exact = ExactSearch.search(q, k, s.points().length, i -> s.points()[i],
        VectorSimilarity.EUCLIDEAN, filter, "exact").hits();

    Map<String, Object> out = new LinkedHashMap<>();
    out.put("strategy", td.strategy());
    out.put("scored", td.visited());
    out.put("hits", td.hits().stream().map(ScoredDoc::ord).toList());
    out.put("exact", exact.stream().map(ScoredDoc::ord).toList());
    out.put("recall", ExactSearch.recall(td.hits(), exact));
    out.put("trace", trace);
    if (filter != null) {
      out.put("filter_matches", filter.stream().toArray());
    }
    return out;
  }

  private static boolean contains(int[] a, int v) {
    for (int x : a) {
      if (x == v) {
        return true;
      }
    }
    return false;
  }

  private static double clamp(double v) {
    return Math.max(0.01, Math.min(0.99, v));
  }
}
