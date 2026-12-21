package io.vse.server.security;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;

/**
 * Central authentication and authorization for the HTTP API. Every route asks
 * {@link #authorize} for one {@link Permission}, optionally scoped to an index.
 *
 * <ul>
 *   <li>{@link Mode#OPEN}: no authentication; every caller is an administrator. Allowed on a
 *       loopback address, or elsewhere only when chosen explicitly ({@code --security open}).
 *   <li>{@link Mode#API_KEY}: every request except liveness, info and the console's static files
 *       needs {@code Authorization: Bearer <key>}; the key's role and index patterns decide.
 *   <li>{@link Mode#READ_ONLY}: the public demo. Anyone may read and run bounded benchmarks;
 *       writes, index management and demo loading are refused, credentials or not.
 * </ul>
 */
public final class Security {

  public enum Mode {
    OPEN, API_KEY, READ_ONLY;

    public static Mode parse(String s) {
      return switch (s.trim().toLowerCase(Locale.ROOT).replace('_', '-')) {
        case "open" -> OPEN;
        case "api-key", "apikey", "auth" -> API_KEY;
        case "read-only", "readonly" -> READ_ONLY;
        default -> throw new IllegalArgumentException("unknown security mode [" + s
            + "]: expected open, api-key or read-only");
      };
    }
  }

  /** Why a request was refused; {@code status} is 401 or 403. */
  public static final class Denied extends RuntimeException {
    public final int status;
    public final String type;

    Denied(int status, String type, String message) {
      super(message, null, false, false);
      this.status = status;
      this.type = type;
    }
  }

  private static final Principal LOCAL_ADMIN =
      new Principal("local", EnumSet.allOf(Permission.class), List.of("*"));
  private static final Principal PUBLIC =
      new Principal("public", EnumSet.of(Permission.READ, Permission.BENCH), List.of("*"));

  private final Mode mode;
  private final ApiKeys keys;

  private Security(Mode mode, ApiKeys keys) {
    this.mode = mode;
    this.keys = keys;
  }

  /** No authentication: for tests, embedded use and servers bound to loopback. */
  public static Security open() {
    return new Security(Mode.OPEN, ApiKeys.empty());
  }

  public static Security readOnly() {
    return new Security(Mode.READ_ONLY, ApiKeys.empty());
  }

  public static Security apiKeys(ApiKeys keys) {
    if (keys.size() == 0) {
      throw new IllegalArgumentException("api-key security needs at least one key");
    }
    return new Security(Mode.API_KEY, keys);
  }

  /**
   * Resolves the server's configuration. With no explicit mode: a keys file means
   * {@code api-key}, a loopback host means {@code open}, and anything else is refused, so a
   * server reachable from the network never accepts unauthenticated writes by default.
   */
  public static Security configure(String explicitMode, String keysFile, String host)
      throws IOException {
    Mode mode;
    if (explicitMode != null && !explicitMode.isBlank()) {
      mode = Mode.parse(explicitMode);
    } else if (keysFile != null && !keysFile.isBlank()) {
      mode = Mode.API_KEY;
    } else if (isLoopback(host)) {
      mode = Mode.OPEN;
    } else {
      throw new IllegalArgumentException("refusing to listen on [" + host + "] without "
          + "authentication. Set --api-keys-file (VSE_API_KEYS_FILE) for authenticated access, "
          + "--security read-only for a public read-only server, or --security open to accept "
          + "unauthenticated writes from the network deliberately.");
    }
    return switch (mode) {
      case OPEN -> open();
      case READ_ONLY -> readOnly();
      case API_KEY -> {
        if (keysFile == null || keysFile.isBlank()) {
          throw new IllegalArgumentException("--security api-key needs --api-keys-file");
        }
        yield apiKeys(ApiKeys.load(Path.of(keysFile)));
      }
    };
  }

  public static boolean isLoopback(String host) {
    try {
      return InetAddress.getByName(host).isLoopbackAddress();
    } catch (UnknownHostException e) {
      return false;
    }
  }

  public Mode mode() {
    return mode;
  }

  /**
   * The caller, from the {@code Authorization} header; null when the header is absent in
   * api-key mode. A header that is present but wrong is refused with 401 at once.
   */
  public Principal authenticate(String authorization) {
    return switch (mode) {
      case OPEN -> LOCAL_ADMIN;
      case READ_ONLY -> PUBLIC;
      case API_KEY -> {
        if (authorization == null || authorization.isBlank()) {
          yield null;
        }
        String[] parts = authorization.trim().split("\\s+", 2);
        if (parts.length != 2 || !parts[0].equalsIgnoreCase("Bearer")) {
          throw new Denied(401, "security_exception",
              "unsupported authorization scheme; send Authorization: Bearer <api key>");
        }
        Principal p = keys.authenticate(parts[1]);
        if (p == null) {
          throw new Denied(401, "security_exception", "invalid API key");
        }
        yield p;
      }
    };
  }

  /** Throws {@link Denied} unless {@code who} holds {@code permission} (on {@code index}). */
  public void authorize(Principal who, Permission permission, String index) {
    if (mode == Mode.READ_ONLY && (permission == Permission.WRITE
        || permission == Permission.MANAGE)) {
      throw new Denied(403, "read_only_exception",
          "this server is read-only: " + permission.name().toLowerCase() + " is disabled");
    }
    if (who == null) {
      throw new Denied(401, "security_exception", "missing credentials; send "
          + "Authorization: Bearer <api key>");
    }
    if (!who.has(permission)) {
      throw new Denied(403, "security_exception", "API key [" + who.name() + "] lacks the ["
          + permission.name().toLowerCase() + "] permission");
    }
    if (index != null && !who.mayAccess(index)) {
      throw new Denied(403, "security_exception", "API key [" + who.name()
          + "] may not access index [" + index + "]");
    }
  }

  /** Whether {@code who} may see {@code index} in cluster-wide listings. */
  public boolean visible(Principal who, String index) {
    return who != null && who.has(Permission.READ) && who.mayAccess(index);
  }
}
