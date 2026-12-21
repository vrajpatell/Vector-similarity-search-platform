package io.vse.server.security;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Who is making a request: a named API key, or the built-in identity of an open or read-only
 * server. {@code indices} are patterns ({@code *} matches any run of characters) restricting the
 * indices the principal may touch; cluster-wide listings are filtered by the same patterns.
 */
public record Principal(String name, Set<Permission> permissions, List<String> indices) {

  public Principal {
    permissions = permissions.isEmpty() ? EnumSet.noneOf(Permission.class)
        : EnumSet.copyOf(permissions);
    indices = List.copyOf(indices);
  }

  public static Principal ofRole(String name, Role role, List<String> indices) {
    return new Principal(name, role.permissions(), indices);
  }

  public boolean has(Permission p) {
    return permissions.contains(p);
  }

  public boolean mayAccess(String index) {
    for (String pattern : indices) {
      if (glob(pattern, index)) {
        return true;
      }
    }
    return false;
  }

  /** {@code *} matches any run of characters, every other character matches itself. */
  static boolean glob(String pattern, String s) {
    int p = 0;
    int i = 0;
    int star = -1;
    int mark = 0;
    while (i < s.length()) {
      if (p < pattern.length() && pattern.charAt(p) == '*') {
        star = p++;
        mark = i;
      } else if (p < pattern.length() && pattern.charAt(p) == s.charAt(i)) {
        p++;
        i++;
      } else if (star >= 0) {
        p = star + 1;
        i = ++mark;
      } else {
        return false;
      }
    }
    while (p < pattern.length() && pattern.charAt(p) == '*') {
      p++;
    }
    return p == pattern.length();
  }
}
