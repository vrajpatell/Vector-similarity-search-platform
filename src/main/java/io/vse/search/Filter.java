package io.vse.search;

import java.util.List;

/** Structured filters (a subset of the Elasticsearch query DSL's filter context). */
public sealed interface Filter {

  /** Exact match on a keyword/number/boolean field. Matches arrays if any element matches. */
  record Term(String field, Object value) implements Filter {}

  /** Matches if the field equals any of the values. */
  record Terms(String field, List<Object> values) implements Filter {}

  /** Numeric range; null bounds are open. */
  record Range(String field, Double gte, Double gt, Double lte, Double lt) implements Filter {}

  /** Field is present and non-null. */
  record Exists(String field) implements Filter {}

  /** Boolean composition. {@code should} requires at least one match when non-empty. */
  record Bool(List<Filter> must, List<Filter> should, List<Filter> mustNot) implements Filter {
    public Bool {
      must = must == null ? List.of() : List.copyOf(must);
      should = should == null ? List.of() : List.copyOf(should);
      mustNot = mustNot == null ? List.of() : List.copyOf(mustNot);
    }
  }
}
