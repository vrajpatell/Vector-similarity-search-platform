package io.vse.server.security;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/** Roles assigned to API keys. Each role includes the permissions of the ones before it. */
public enum Role {
  READER(EnumSet.of(Permission.READ)),
  WRITER(EnumSet.of(Permission.READ, Permission.WRITE)),
  ADMIN(EnumSet.allOf(Permission.class));

  private final Set<Permission> permissions;

  Role(Set<Permission> permissions) {
    this.permissions = permissions;
  }

  public Set<Permission> permissions() {
    return permissions;
  }

  public static Role parse(String s) {
    try {
      return valueOf(s.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException | NullPointerException e) {
      throw new IllegalArgumentException("unknown role [" + s + "]: expected reader, writer or admin");
    }
  }
}
