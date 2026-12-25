package io.github.choinchan.approvalflow;

import java.util.Set;

/** Who is acting. The library trusts this value; authenticating the person is the caller's job. */
public record Actor(String id, Set<String> roles) {

    static final int ID_MAX = 60;

    public Actor {
        if (id == null || id.isBlank()) {
            throw new ApprovalException(ApprovalException.Code.BAD_REQUEST, "actor id is required");
        }
        if (id.length() > ID_MAX) {
            throw new ApprovalException(ApprovalException.Code.BAD_REQUEST,
                    "actor id may have " + ID_MAX + " characters");
        }
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    public static Actor of(String id, String... roles) {
        return new Actor(id, Set.of(roles));
    }

    public boolean hasRole(String role) {
        return roles.contains(role);
    }
}
