package io.vse.bench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.vse.core.VectorSimilarity;
import io.vse.engine.Document;
import io.vse.engine.IndexSettings;
import io.vse.engine.SearchIndex;
import io.vse.search.Filter;
import io.vse.search.SearchRequest;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Measures the heap cost of metadata postings and the latency of metadata filters, using only the
 * public engine API so the same file compiles against older versions for a baseline.
 *
 * <p>Method: for each workload, two indices hold the same documents, vectors and field values;
 * in the <em>baseline</em> every document's field holds one shared constant, in the
 * <em>measured</em> index it holds the workload's values. Field values are created up front and
 * kept reachable for the whole run, so their strings and boxes are not counted. The difference in
 * retained heap after full GCs is therefore the cost of indexing the distinct values; it is
 * divided by the number of distinct values. Filter latency is the time of a search whose text
 * query matches nothing, which is dominated by evaluating the filter.
 *
 * <pre>
 * java -Xmx6g -XX:+UseSerialGC -cp target/classes:... io.vse.bench.MetadataMemoryBench \
 *     --workloads 1000x1000,10000x10000,100000x100000,100000x1000,100000x10000 --out m.json
 * </pre>
 *
 * Workloads are {@code docs x distinct}. Use SerialGC: its used-heap figure after a full GC is
 * exact, where G1 rounds to regions and makes small deltas noisy.
 */
public final class MetadataMemoryBench {

  private MetadataMemoryBench() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = new LinkedHashMap<>();
    for (int i = 0; i + 1 < args.length; i += 2) {
      opts.put(args[i].replaceFirst("^--", ""), args[i + 1]);
    }
    String[] workloads = opts.getOrDefault("workloads",
        "1000x1000,10000x10000,100000x100000,100000x1000,100000x10000").split(",");
    String label = opts.getOrDefault("label", "current");
    int queries = Integer.parseInt(opts.getOrDefault("queries", "200"));

    ObjectMapper json = new ObjectMapper();
    if (opts.containsKey("single")) { // child mode: one workload, one JSON line on stdout
      String[] p = opts.get("single").split("x");
      run("keyword", 5_000, 5_000, queries); // warm-up: class loading, JIT, map growth paths
      run("numeric", 5_000, 5_000, queries);
      Map<String, Object> r = run(opts.get("kind"), Integer.parseInt(p[0]),
          Integer.parseInt(p[1]), queries);
      System.out.println("RESULT " + json.writeValueAsString(r));
      return;
    }
    // Each workload runs in its own JVM: heap left behind by one workload (JIT data, grown
    // internal tables) otherwise shifts the next one's baseline by hundreds of kilobytes.
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    List<Map<String, Object>> results = new ArrayList<>();
    for (String w : workloads) {
      for (String kind : new String[] {"keyword", "numeric"}) {
        Process child = new ProcessBuilder(javaBin, "-Xmx" + opts.getOrDefault("xmx", "6g"),
            "-XX:+UseSerialGC", "-cp", System.getProperty("java.class.path"),
            MetadataMemoryBench.class.getName(), "--single", w.trim(), "--kind", kind,
            "--queries", Integer.toString(queries))
            .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String out = new String(child.getInputStream().readAllBytes());
        int exit = child.waitFor();
        String line = out.lines().filter(l -> l.startsWith("RESULT ")).findFirst().orElse(null);
        Map<String, Object> r = new LinkedHashMap<>();
        if (exit != 0 || line == null) {
          r.put("kind", kind);
          r.put("workload", w.trim());
          r.put("error", "child exited with " + exit + " (out of memory with -Xmx"
              + opts.getOrDefault("xmx", "6g") + "?)");
        } else {
          @SuppressWarnings("unchecked")
          Map<String, Object> parsed = json.readValue(line.substring(7), Map.class);
          r.putAll(parsed);
        }
        r.put("label", label);
        results.add(r);
        System.err.println(r);
      }
    }
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("benchmark", "metadata_memory");
    report.put("label", label);
    report.put("java", System.getProperty("java.version"));
    report.put("child_max_heap", "-Xmx" + opts.getOrDefault("xmx", "6g"));
    report.put("gc", "serial");
    report.put("results", results);
    String text = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
        .writeValueAsString(report);
    if (opts.containsKey("out")) {
      Files.writeString(Path.of(opts.get("out")), text);
    }
    System.out.println(text);
  }

  static Map<String, Object> run(String kind, int docs, int distinct, int queries) {
    Random rnd = new Random(17);
    float[][] vectors = new float[docs][];
    Object[] values = new Object[docs];
    Object[] pool = new Object[distinct];
    for (int i = 0; i < distinct; i++) {
      pool[i] = kind.equals("keyword") ? "value-" + i : (Object) (i + 0.25); // distinct doubles
    }
    for (int i = 0; i < docs; i++) {
      vectors[i] = new float[] {rnd.nextFloat(), rnd.nextFloat()};
      values[i] = pool[i % distinct]; // round-robin: each value spread across the ordinal space
    }
    Object constant = kind.equals("keyword") ? "constant" : (Object) 0.25;

    long before = retainedHeap();
    SearchIndex baseline = build(vectors, i -> constant);
    long baselineBytes = retainedHeap() - before;
    close(baseline);
    baseline = null;

    before = retainedHeap();
    long t0 = System.nanoTime();
    SearchIndex measured = build(vectors, i -> values[i]);
    long buildMillis = (System.nanoTime() - t0) / 1_000_000;
    long measuredBytes = retainedHeap() - before;

    Map<String, Object> r = new LinkedHashMap<>();
    r.put("kind", kind);
    r.put("docs", docs);
    r.put("distinct_values", distinct);
    r.put("baseline_heap_bytes", baselineBytes);
    r.put("measured_heap_bytes", measuredBytes);
    long delta = measuredBytes - baselineBytes;
    r.put("metadata_heap_bytes", delta);
    r.put("bytes_per_distinct_value", delta / distinct);
    r.put("build_millis", buildMillis);
    Object stats = measured.stats().get("metadata");
    if (stats != null) {
      r.put("engine_metadata_stats", stats);
    }

    Map<String, Object> latency = new LinkedHashMap<>();
    if (kind.equals("keyword")) {
      latency.put("term_unique_micros", time(measured, queries,
          q -> new Filter.Term("f", pool[(q * 7919) % distinct])));
      latency.put("terms_8_micros", time(measured, queries, q -> {
        List<Object> vs = new ArrayList<>();
        for (int j = 0; j < 8; j++) {
          vs.add(pool[(q * 31 + j * 997) % distinct]);
        }
        return new Filter.Terms("f", vs);
      }));
    } else {
      for (double sel : new double[] {0.5, 0.2, 0.05, 0.005}) {
        int width = Math.max(1, (int) Math.round(distinct * sel));
        latency.put("range_" + pct(sel) + "_micros", time(measured, queries, q -> {
          int lo = (q * 7919) % Math.max(1, distinct - width + 1);
          return new Filter.Range("f", lo + 0.25, null, lo + width - 1 + 0.25, null);
        }));
      }
    }
    latency.put("exists_micros", time(measured, queries, q -> new Filter.Exists("f")));
    r.put("filter_latency_p50", latency);
    close(measured);
    return r;
  }

  private static void close(SearchIndex idx) {
    try {
      idx.close();
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private static String pct(double sel) {
    String s = Double.toString(sel * 100);
    return (s.endsWith(".0") ? s.substring(0, s.length() - 2) : s).replace('.', '_') + "pct";
  }

  private static SearchIndex build(float[][] vectors, java.util.function.IntFunction<Object> value) {
    SearchIndex idx = SearchIndex.inMemory("m", new IndexSettings(2, VectorSimilarity.EUCLIDEAN,
        IndexSettings.IndexType.FLAT, null, null, null));
    for (int i = 0; i < vectors.length; i++) {
      idx.index(new Document("d" + i, vectors[i], null, Map.of("f", value.apply(i))));
    }
    return idx;
  }

  /** Median microseconds of a search whose only real work is the filter. */
  private static long time(SearchIndex idx, int queries,
      java.util.function.IntFunction<Filter> filter) {
    for (int q = 0; q < Math.min(50, queries); q++) {
      idx.search(new SearchRequest(null, "zzzz-no-such-term", filter.apply(q), 10, null, false));
    }
    long[] t = new long[queries];
    for (int q = 0; q < queries; q++) {
      Filter f = filter.apply(q);
      long s = System.nanoTime();
      idx.search(new SearchRequest(null, "zzzz-no-such-term", f, 10, null, false));
      t[q] = (System.nanoTime() - s) / 1000;
    }
    Arrays.sort(t);
    return t[queries / 2];
  }

  static long retainedHeap() {
    for (int i = 0; i < 4; i++) {
      System.gc();
      try {
        Thread.sleep(60);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }
}
