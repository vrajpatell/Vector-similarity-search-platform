package io.vse.engine;

import java.util.Map;

/**
 * A document: an external id, an optional dense vector, an optional full text field and
 * arbitrary scalar metadata fields usable in filters.
 */
public record Document(String id, float[] vector, String text, Map<String, Object> fields) {

  public static final int MAX_ID_LENGTH = 512;

  public Document {
    if (id == null || id.isEmpty()) {
      throw new IllegalArgumentException("document id must not be empty");
    }
    if (id.length() > MAX_ID_LENGTH) {
      throw new IllegalArgumentException("document id longer than " + MAX_ID_LENGTH + " chars");
    }
    fields = fields == null ? Map.of() : Map.copyOf(fields);
  }
}
