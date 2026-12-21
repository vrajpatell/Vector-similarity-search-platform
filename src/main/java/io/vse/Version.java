package io.vse;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/** The build's version, stamped from the Maven POM into {@code io/vse/version.properties}. */
public final class Version {

  /** e.g. {@code 0.2.0-SNAPSHOT}; {@code unknown} when run from unfiltered sources. */
  public static final String CURRENT = load();

  private Version() {}

  private static String load() {
    try (InputStream in = Version.class.getResourceAsStream("/io/vse/version.properties")) {
      if (in == null) {
        return "unknown";
      }
      Properties p = new Properties();
      p.load(in);
      String v = p.getProperty("version", "unknown");
      return v.startsWith("${") ? "unknown" : v;
    } catch (IOException e) {
      return "unknown";
    }
  }
}
