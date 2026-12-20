package io.vse.text;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A small standard analyzer: Unicode-aware tokenization on letter/digit runs, lower casing,
 * English stop word removal and a conservative plural stemmer.
 */
public final class Analyzer {

  private static final Set<String> STOP_WORDS = Set.of(
      "a", "an", "and", "are", "as", "at", "be", "but", "by", "for", "if", "in", "into", "is",
      "it", "no", "not", "of", "on", "or", "such", "that", "the", "their", "then", "there",
      "these", "they", "this", "to", "was", "will", "with");

  public List<String> analyze(String text) {
    List<String> tokens = new ArrayList<>();
    if (text == null || text.isEmpty()) {
      return tokens;
    }
    int start = -1;
    for (int i = 0; i <= text.length(); i++) {
      boolean wordChar = i < text.length() && Character.isLetterOrDigit(text.charAt(i));
      if (wordChar && start < 0) {
        start = i;
      } else if (!wordChar && start >= 0) {
        String t = text.substring(start, i).toLowerCase(Locale.ROOT);
        if (!STOP_WORDS.contains(t)) {
          tokens.add(stem(t));
        }
        start = -1;
      }
    }
    return tokens;
  }

  /** S-stemmer (Harman, 1991): handles the most common English plural forms only. */
  static String stem(String t) {
    int n = t.length();
    if (n > 4 && t.endsWith("ies") && !t.endsWith("eies") && !t.endsWith("aies")) {
      return t.substring(0, n - 3) + "y";
    }
    if (n > 3 && t.endsWith("es") && !t.endsWith("aes") && !t.endsWith("ees") && !t.endsWith("oes")) {
      return t.substring(0, n - 1);
    }
    if (n > 3 && t.endsWith("s") && !t.endsWith("us") && !t.endsWith("ss")) {
      return t.substring(0, n - 1);
    }
    return t;
  }
}
