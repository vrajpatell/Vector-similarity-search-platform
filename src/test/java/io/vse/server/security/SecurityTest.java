package io.vse.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecurityTest {

  @TempDir
  Path dir;

  @Test
  void globPatterns() {
    assertTrue(Principal.glob("*", "anything"));
    assertTrue(Principal.glob("logs-*", "logs-2026"));
    assertFalse(Principal.glob("logs-*", "products"));
    assertTrue(Principal.glob("*-prod", "eu-prod"));
    assertTrue(Principal.glob("a*b*c", "axxbyyc"));
    assertFalse(Principal.glob("a*b*c", "axxbyy"));
    assertTrue(Principal.glob("exact", "exact"));
    assertFalse(Principal.glob("exact", "exact2"));
  }

  @Test
  void keysFileHoldsDigestsAndRejectsMalformedEntries() throws Exception {
    String key = ApiKeys.generate();
    assertTrue(key.startsWith("vse_") && key.length() == 47, key);
    Path file = dir.resolve("keys.json");
    Files.writeString(file, "{\"keys\":[{\"name\":\"w\",\"role\":\"writer\",\"indices\":[\"logs-*\"],"
        + "\"sha256\":\"" + ApiKeys.sha256Hex(key) + "\"}]}");
    ApiKeys keys = ApiKeys.load(file);
    Principal p = keys.authenticate(key);
    assertEquals("w", p.name());
    assertTrue(p.has(Permission.WRITE));
    assertFalse(p.has(Permission.MANAGE));
    assertTrue(p.mayAccess("logs-1"));
    assertFalse(p.mayAccess("products"));
    assertNull(keys.authenticate(key + "x"));
    assertNull(keys.authenticate(""));
    assertNull(keys.authenticate(null));

    // A plaintext key where the digest belongs is refused, as are duplicates and bad roles.
    Files.writeString(file, "{\"keys\":[{\"name\":\"w\",\"role\":\"writer\",\"sha256\":\"" + key + "\"}]}");
    assertThrows(IllegalArgumentException.class, () -> ApiKeys.load(file));
    String d = ApiKeys.sha256Hex(key);
    Files.writeString(file, "{\"keys\":[{\"name\":\"a\",\"role\":\"reader\",\"sha256\":\"" + d
        + "\"},{\"name\":\"b\",\"role\":\"reader\",\"sha256\":\"" + d + "\"}]}");
    assertThrows(IllegalArgumentException.class, () -> ApiKeys.load(file));
    Files.writeString(file, "{\"keys\":[{\"name\":\"a\",\"role\":\"root\",\"sha256\":\"" + d + "\"}]}");
    assertThrows(IllegalArgumentException.class, () -> ApiKeys.load(file));
  }

  @Test
  void remoteWritableAccessNeedsExplicitConfiguration() throws Exception {
    assertEquals(Security.Mode.OPEN, Security.configure(null, null, "127.0.0.1").mode());
    assertEquals(Security.Mode.OPEN, Security.configure(null, null, "localhost").mode());
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> Security.configure(null, null, "0.0.0.0"));
    assertTrue(e.getMessage().contains("refusing"), e.getMessage());
    assertEquals(Security.Mode.READ_ONLY, Security.configure("read-only", null, "0.0.0.0").mode());
    assertEquals(Security.Mode.OPEN, Security.configure("open", null, "0.0.0.0").mode());
    assertThrows(IllegalArgumentException.class, () -> Security.configure("api-key", null, "0.0.0.0"));

    Path file = dir.resolve("keys.json");
    Files.writeString(file, "{\"keys\":[{\"name\":\"a\",\"role\":\"admin\",\"sha256\":\""
        + ApiKeys.sha256Hex(ApiKeys.generate()) + "\"}]}");
    assertEquals(Security.Mode.API_KEY, Security.configure(null, file.toString(), "0.0.0.0").mode());
    Files.writeString(file, "{\"keys\":[]}");
    assertThrows(IllegalArgumentException.class, () -> Security.configure(null, file.toString(), "0.0.0.0"));
  }

  @Test
  void readOnlyModeRefusesWritesWhateverTheCaller() {
    Security s = Security.readOnly();
    Principal p = s.authenticate("Bearer anything");
    s.authorize(p, Permission.READ, "x");
    s.authorize(p, Permission.BENCH, null);
    for (Permission denied : List.of(Permission.WRITE, Permission.MANAGE)) {
      Security.Denied d = assertThrows(Security.Denied.class, () -> s.authorize(p, denied, "x"));
      assertEquals(403, d.status);
    }
  }
}
