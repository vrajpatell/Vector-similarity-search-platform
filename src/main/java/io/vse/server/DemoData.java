package io.vse.server;

import io.vse.core.VectorSimilarity;
import io.vse.engine.BulkOp;
import io.vse.engine.Document;
import io.vse.engine.IndexSettings;
import io.vse.engine.SearchEngine;
import io.vse.engine.SearchIndex;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Generates a synthetic product catalogue whose vectors and text agree: each category is a
 * cluster in vector space and each product type a sub-cluster, and titles use that category's
 * vocabulary. So "more like this" returns the same kind of product, BM25 matches the words, and
 * hybrid search has something real to fuse.
 */
final class DemoData {

  private record Category(String name, String[] types, String[] adjectives, double basePrice) {}

  private static final Category[] CATEGORIES = {
      new Category("shoes", new String[] {"running shoes", "trail runners", "hiking boots", "sneakers", "sandals"},
          new String[] {"lightweight", "waterproof", "cushioned", "breathable", "grippy"}, 90),
      new Category("jackets", new String[] {"rain jacket", "down parka", "fleece", "softshell", "windbreaker"},
          new String[] {"insulated", "packable", "waterproof", "warm", "windproof"}, 160),
      new Category("electronics", new String[] {"headphones", "smartwatch", "earbuds", "speaker", "e-reader"},
          new String[] {"wireless", "noise-cancelling", "compact", "long-battery", "bluetooth"}, 140),
      new Category("kitchen", new String[] {"chef knife", "cast iron skillet", "espresso maker", "blender", "dutch oven"},
          new String[] {"stainless", "nonstick", "professional", "enameled", "powerful"}, 80),
      new Category("camping", new String[] {"tent", "sleeping bag", "camp stove", "headlamp", "backpack"},
          new String[] {"ultralight", "4-season", "rugged", "compact", "waterproof"}, 120),
      new Category("books", new String[] {"novel", "cookbook", "field guide", "biography", "travel guide"},
          new String[] {"bestselling", "illustrated", "hardcover", "classic", "award-winning"}, 22),
      new Category("fitness", new String[] {"yoga mat", "kettlebell", "resistance bands", "foam roller", "jump rope"},
          new String[] {"non-slip", "adjustable", "durable", "portable", "eco-friendly"}, 35),
      new Category("home", new String[] {"desk lamp", "throw blanket", "air purifier", "plant pot", "wall clock"},
          new String[] {"minimalist", "cozy", "quiet", "ceramic", "modern"}, 55),
  };
  private static final String[] BRANDS = {"Northpeak", "Avella", "Kestrel", "Lumen", "Orbit", "Tidewater",
      "Ironwood", "Halcyon"};

  private DemoData() {}

  /**
   * Loads the catalogue into {@code name}. Every parameter is validated before anything is
   * touched. The data is built in a staging index and swapped in only when complete, so a
   * failed or interrupted load never leaves a half-built index under {@code name}. An existing
   * index is replaced only when {@code replace} is set, and stays searchable until the swap.
   */
  static Map<String, Object> load(SearchEngine engine, String name, int n, int dims, String type,
      boolean replace) throws IOException {
    SearchEngine.validateName(name);
    if (SearchEngine.isStaging(name)) {
      throw new IllegalArgumentException("[" + name + "] is reserved for staging indices");
    }
    if (n < 10 || n > 100_000) {
      throw new IllegalArgumentException("n must be in [10, 100000]");
    }
    if (dims < 8 || dims > 1_024) {
      throw new IllegalArgumentException("dims must be in [8, 1024]");
    }
    IndexSettings.IndexType indexType;
    try {
      indexType = IndexSettings.IndexType.valueOf(type.toUpperCase(java.util.Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("type must be flat, hnsw or ivf, got [" + type + "]");
    }
    if (engine.exists(name) && !replace) {
      throw new IllegalStateException("index [" + name + "] already exists; send \"replace\": "
          + "true to rebuild it (it stays searchable until the new one is complete)");
    }
    SearchIndex index = engine.createStaging(name, new IndexSettings(dims, VectorSimilarity.COSINE,
        indexType, null, io.vse.index.ivf.IvfConfig.of(Math.max(8, (int) Math.sqrt(n)), 8,
        io.vse.index.ivf.IvfConfig.Quantization.INT8, Math.max(1, dims / 8)),
        io.vse.storage.Durability.ASYNC));
    try {
      Map<String, Object> out = fill(index, name, n, dims, indexType);
      engine.promote(index.name(), name, replace);
      return out;
    } catch (IOException | RuntimeException e) {
      try {
        if (engine.exists(index.name())) {
          engine.delete(index.name());
        }
      } catch (IOException | RuntimeException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  private static Map<String, Object> fill(SearchIndex index, String name, int n, int dims,
      IndexSettings.IndexType indexType) {
    SplittableRandom rnd = new SplittableRandom(2024);
    float[][] catCentres = new float[CATEGORIES.length][];
    float[][][] typeCentres = new float[CATEGORIES.length][][];
    for (int c = 0; c < CATEGORIES.length; c++) {
      catCentres[c] = gaussian(rnd, dims, 1.0);
      typeCentres[c] = new float[CATEGORIES[c].types().length][];
      for (int t = 0; t < typeCentres[c].length; t++) {
        typeCentres[c][t] = add(catCentres[c], gaussian(rnd, dims, 0.55));
      }
    }
    long t0 = System.nanoTime();
    List<BulkOp> batch = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      int c = rnd.nextInt(CATEGORIES.length);
      Category cat = CATEGORIES[c];
      int t = rnd.nextInt(cat.types().length);
      String adj1 = cat.adjectives()[rnd.nextInt(cat.adjectives().length)];
      String adj2 = cat.adjectives()[rnd.nextInt(cat.adjectives().length)];
      String brand = BRANDS[rnd.nextInt(BRANDS.length)];
      String title = brand + " " + adj1 + (adj2.equals(adj1) ? "" : " " + adj2) + " " + cat.types()[t];
      float[] vector = add(typeCentres[c][t], gaussian(rnd, dims, 0.35));
      double price = Math.round(cat.basePrice() * Math.exp(0.45 * rnd.nextGaussian()) * 100) / 100.0;
      Map<String, Object> fields = new LinkedHashMap<>();
      fields.put("category", cat.name());
      fields.put("type", cat.types()[t]);
      fields.put("brand", brand);
      fields.put("price", price);
      fields.put("rating", Math.round((3.0 + 2.0 * rnd.nextDouble()) * 10) / 10.0);
      fields.put("in_stock", rnd.nextDouble() < 0.8);
      batch.add(new BulkOp.Index(new Document("p" + i, vector, title, fields)));
      if (batch.size() == 2_000) {
        index.bulk(batch);
        batch.clear();
      }
    }
    if (!batch.isEmpty()) {
      index.bulk(batch);
    }
    double seconds = (System.nanoTime() - t0) / 1e9;
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("index", name);
    out.put("docs", index.docCount());
    out.put("dims", dims);
    out.put("type", indexType.name().toLowerCase());
    out.put("seconds", seconds);
    out.put("categories", java.util.Arrays.stream(CATEGORIES).map(Category::name).toList());
    out.put("brands", List.of(BRANDS));
    return out;
  }

  private static float[] gaussian(SplittableRandom rnd, int dims, double sd) {
    float[] v = new float[dims];
    for (int i = 0; i < dims; i++) {
      v[i] = (float) (sd * rnd.nextGaussian());
    }
    return v;
  }

  private static float[] add(float[] a, float[] b) {
    float[] out = new float[a.length];
    for (int i = 0; i < a.length; i++) {
      out[i] = a[i] + b[i];
    }
    return out;
  }
}
