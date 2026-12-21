package io.vse.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.core.VectorSimilarity;
import io.vse.engine.Document;
import io.vse.engine.IndexSettings;
import io.vse.engine.SearchEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The demo loader must never destroy data it was not explicitly asked to replace. */
class DemoDataTest {

  @TempDir
  Path dir;

  static void production(SearchEngine engine) throws Exception {
    var idx = engine.create("demo-products", IndexSettings.hnsw(4, VectorSimilarity.COSINE));
    idx.index(new Document("keep-me", new float[] {1, 0, 0, 0}, "precious", Map.of("owner", "prod")));
  }

  @Test
  void stagingNamesAreReservedButStagingStillWorks() throws Exception {
    try (SearchEngine engine = new SearchEngine(dir, 1 << 20)) {
      IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
          engine.create("a.staging-1", IndexSettings.hnsw(4, VectorSimilarity.COSINE)));
      assertTrue(e.getMessage().contains("reserved"), e.getMessage());
      DemoData.load(engine, "fresh", 20, 8, "hnsw", false);
      assertEquals(20, engine.get("fresh").docCount());
    }
  }

  @Test
  void refusesToReplaceAnExistingIndexUnlessAsked() throws Exception {
    try (SearchEngine engine = new SearchEngine(dir, 1 << 20)) {
      production(engine);
      IllegalStateException e = assertThrows(IllegalStateException.class,
          () -> DemoData.load(engine, "demo-products", 50, 8, "hnsw", false));
      assertTrue(e.getMessage().contains("replace"), e.getMessage());
      assertNotNull(engine.get("demo-products").get("keep-me"));
      assertEquals(1, engine.all().size(), "no staging index left behind");
    }
  }

  @Test
  void invalidSettingsAreRejectedBeforeAnythingIsTouched() throws Exception {
    try (SearchEngine engine = new SearchEngine(dir, 1 << 20)) {
      production(engine);
      assertThrows(IllegalArgumentException.class,
          () -> DemoData.load(engine, "demo-products", 5, 8, "hnsw", true));
      assertThrows(IllegalArgumentException.class,
          () -> DemoData.load(engine, "demo-products", 50, 4, "hnsw", true));
      assertThrows(IllegalArgumentException.class,
          () -> DemoData.load(engine, "demo-products", 50, 8, "annoy", true));
      assertThrows(IllegalArgumentException.class,
          () -> DemoData.load(engine, "Bad Name", 50, 8, "hnsw", true));
      assertNotNull(engine.get("demo-products").get("keep-me"));
      assertEquals(4, engine.get("demo-products").settings().dims());
      assertEquals(1, engine.all().size());
    }
  }

  @Test
  void explicitReplacementSwapsInACompleteIndexAndSurvivesRestart() throws Exception {
    try (SearchEngine engine = new SearchEngine(dir, 1 << 20)) {
      production(engine);
      Map<String, Object> r = DemoData.load(engine, "demo-products", 60, 8, "ivf", true);
      assertEquals(60, r.get("docs"));
      assertEquals(60, engine.get("demo-products").docCount());
      assertEquals(8, engine.get("demo-products").settings().dims());
      assertEquals("demo-products", engine.get("demo-products").name());
      assertEquals(1, engine.all().size(), "staging index promoted, not left behind");
    }
    try (SearchEngine engine = new SearchEngine(dir, 1 << 20)) {
      assertEquals(1, engine.all().size());
      assertEquals(60, engine.get("demo-products").docCount());
      assertTrue(engine.get("demo-products").get("keep-me") == null);
    }
    try (var left = Files.list(dir.resolve("replaced"))) {
      assertEquals(0, left.count(), "the replaced index is removed only after a successful swap");
    }
  }

  @Test
  void newIndexIsCreatedThroughStagingInMemoryToo() throws Exception {
    try (SearchEngine engine = SearchEngine.inMemory()) {
      DemoData.load(engine, "demo-products", 40, 8, "flat", false);
      assertEquals(40, engine.get("demo-products").docCount());
      assertEquals("demo-products", engine.get("demo-products").name());
      assertEquals(1, engine.all().size());
      assertFalse(engine.exists("demo-products.staging"));
      // Replace in memory too.
      DemoData.load(engine, "demo-products", 30, 8, "hnsw", true);
      assertEquals(30, engine.get("demo-products").docCount());
      assertEquals(1, engine.all().size());
    }
  }

  @Test
  void promoteNeverOverwritesWithoutReplace() throws Exception {
    try (SearchEngine engine = new SearchEngine(dir, 1 << 20)) {
      production(engine);
      var staging = engine.createStaging("demo-products", IndexSettings.hnsw(4, VectorSimilarity.COSINE));
      assertThrows(SearchEngine.IndexAlreadyExistsException.class,
          () -> engine.promote(staging.name(), "demo-products", false));
      assertNotNull(engine.get("demo-products").get("keep-me"));
      assertTrue(engine.exists(staging.name()), "the staging index is kept for the caller");
    }
  }
}
