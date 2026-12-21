package io.vse.server.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * API keys, loaded from a JSON file that holds only their SHA-256 digests:
 *
 * <pre>{@code
 * {"keys": [
 *   {"name": "ingest", "role": "writer", "indices": ["products*"], "sha256": "9f86d0..."},
 *   {"name": "ops",    "role": "admin",  "indices": ["*"],         "sha256": "2c26b4..."}
 * ]}
 * }</pre>
 *
 * Keys are 256-bit random tokens ({@link #generate}), so a single unsalted SHA-256 is enough to
 * make a leaked file useless (unlike passwords, they cannot be guessed from a dictionary).
 * Clients send them as {@code Authorization: Bearer <key>} (RFC 6750); keys in URLs are never
 * accepted, and neither keys nor digests are logged.
 *
 * <p>Run {@code java -cp vse.jar io.vse.server.security.ApiKeys <name> <role> [index-pattern...]}
 * to mint a key: it prints the key once and the JSON entry to add to the file.
 */
public final class ApiKeys {

  private record Entry(byte[] digest, Principal principal) {}

  private final List<Entry> entries;

  private ApiKeys(List<Entry> entries) {
    this.entries = List.copyOf(entries);
  }

  public static ApiKeys empty() {
    return new ApiKeys(List.of());
  }

  public static ApiKeys load(Path file) throws IOException {
    JsonNode root = new ObjectMapper().readTree(file.toFile());
    JsonNode keys = root == null ? null : root.get("keys");
    if (keys == null || !keys.isArray()) {
      throw new IllegalArgumentException(file + ": expected {\"keys\": [...]}");
    }
    List<Entry> out = new ArrayList<>();
    Set<String> names = new HashSet<>();
    Set<String> digests = new HashSet<>();
    for (JsonNode k : keys) {
      String name = k.path("name").asText("");
      String hex = k.path("sha256").asText("").toLowerCase();
      if (name.isBlank() || !names.add(name)) {
        throw new IllegalArgumentException(file + ": every key needs a unique [name]");
      }
      if (!hex.matches("[0-9a-f]{64}") || !digests.add(hex)) {
        throw new IllegalArgumentException(file + ": key [" + name
            + "] needs a unique [sha256] of 64 hex digits (the digest, never the key itself)");
      }
      Role role = Role.parse(k.path("role").asText(null));
      List<String> indices = new ArrayList<>();
      if (k.has("indices")) {
        k.get("indices").forEach(i -> indices.add(i.asText()));
      } else {
        indices.add("*");
      }
      out.add(new Entry(HexFormat.of().parseHex(hex), Principal.ofRole(name, role, indices)));
    }
    return new ApiKeys(out);
  }

  public int size() {
    return entries.size();
  }

  /** The principal for {@code key}, or null. Compares every digest in constant time. */
  public Principal authenticate(String key) {
    if (key == null || key.isEmpty() || key.length() > 512) {
      return null;
    }
    byte[] digest = sha256(key);
    Principal found = null;
    for (Entry e : entries) {
      if (MessageDigest.isEqual(e.digest(), digest)) {
        found = e.principal();
      }
    }
    return found;
  }

  public static String sha256Hex(String key) {
    return HexFormat.of().formatHex(sha256(key));
  }

  private static byte[] sha256(String key) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A new random key: {@code vse_} followed by 43 base64url characters (256 bits). */
  public static String generate() {
    byte[] b = new byte[32];
    new SecureRandom().nextBytes(b);
    return "vse_" + Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  public static void main(String[] args) {
    if (args.length < 2) {
      System.err.println("usage: ApiKeys <name> <reader|writer|admin> [index-pattern ...]");
      System.exit(2);
    }
    Role role = Role.parse(args[1]);
    List<String> indices = args.length > 2 ? List.of(args).subList(2, args.length) : List.of("*");
    String key = generate();
    ObjectMapper json = new ObjectMapper();
    var entry = json.createObjectNode();
    entry.put("name", args[0]);
    entry.put("role", role.name().toLowerCase());
    indices.forEach(entry.putArray("indices")::add);
    entry.put("sha256", sha256Hex(key));
    System.out.println("API key (shown once; store it in a secret manager):");
    System.out.println("  " + key);
    System.out.println("Add this entry to the keys file:");
    System.out.println("  " + entry);
  }
}
