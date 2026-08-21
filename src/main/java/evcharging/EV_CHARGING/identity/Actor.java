package evcharging.EV_CHARGING.identity;

import java.util.Set;

import org.springframework.security.access.AccessDeniedException;

public record Actor(long id, Set<String> roles) {
    public Actor {
        roles = Set.copyOf(roles);
    }

    public void requireOwner(String role, long resourceOwnerId) {
        if (id != resourceOwnerId || !roles.contains(role)) {
            throw new AccessDeniedException("Access denied");
        }
    }
}
