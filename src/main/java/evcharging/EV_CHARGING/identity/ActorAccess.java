package evcharging.EV_CHARGING.identity;

import java.util.HashSet;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ActorAccess {
    private final JdbcClient db;

    ActorAccess(JdbcClient db) {
        this.db = db;
    }

    Actor current(long id) {
        var roles = db.sql("""
                select role from ev_mvp.user_role join ev_mvp.app_user on user_id = id
                where id = ? and verified_at is not null and disabled_at is null
                """).param(id).query(String.class).list();
        if (roles.isEmpty()) {
            throw new BadCredentialsException("Account unavailable");
        }
        return new Actor(id, new HashSet<>(roles));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void lockRole(Actor actor, String role) {
        boolean active = db.sql("""
                select id from ev_mvp.app_user
                where id = ? and verified_at is not null and disabled_at is null for share
                """).param(actor.id()).query(Long.class).optional().isPresent();
        if (!active || db.sql("""
                select role from ev_mvp.user_role where user_id = ? and role = ? for share
                """).params(actor.id(), role).query(String.class).optional().isEmpty()) {
            throw new AccessDeniedException("Access denied");
        }
    }
}
