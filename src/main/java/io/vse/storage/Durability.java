package io.vse.storage;

import java.util.Locale;

/** When write-ahead log entries are fsynced (mirrors Elasticsearch's translog durability). */
public enum Durability {
  /** fsync before acknowledging each request (group committed across concurrent writers). */
  REQUEST,
  /** fsync in the background every sync interval; a crash can lose the last interval. */
  ASYNC;

  public static Durability parse(String s) {
    return valueOf(s.trim().toUpperCase(Locale.ROOT));
  }
}
