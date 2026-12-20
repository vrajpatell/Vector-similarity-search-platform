package io.vse.core;

/** A document ordinal and its similarity score. */
public record ScoredDoc(int ord, float score) implements Comparable<ScoredDoc> {

  /** Natural order: descending score, ties broken by ascending ordinal (deterministic output). */
  @Override
  public int compareTo(ScoredDoc o) {
    int c = Float.compare(o.score, score);
    return c != 0 ? c : Integer.compare(ord, o.ord);
  }
}
