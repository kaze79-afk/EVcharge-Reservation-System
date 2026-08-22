package evcharging.EV_CHARGING.identity;

import evcharging.EV_CHARGING.request.ApiError;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Sessions {
    record Grant(String accessToken, Instant expiresAt, String refresh) {}
    private record Session(UUID id, UUID family, long userId, boolean revoked, boolean expired) {}

    private final JdbcClient db;
    private final JwtEncoder encoder;

    Sessions(JdbcClient db, JwtEncoder encoder) {
        this.db = db;
        this.encoder = encoder;
    }

    @Transactional
    public Grant login(long userId) {
        if (!lockAccount(userId) || !hasRole(userId)) {
            throw new ApiError.Failure(ApiError.UNAUTHENTICATED);
        }
        return issue(userId, UUID.randomUUID(), null);
    }

    @Transactional
    public Optional<Grant> refresh(String token) {
        return session(token).flatMap(current -> {
            if (current.revoked() || !hasRole(current.userId())) {
                revoke(current);
                // Returning normally commits revocation before the controller sends 401.
                return Optional.empty();
            }
            if (current.expired()) return Optional.empty();
            return Optional.of(issue(current.userId(), current.family(), current.id()));
        });
    }

    @Transactional
    public void logout(String token) {
        session(token).ifPresent(this::revoke);
    }

    private Optional<Session> session(String token) {
        if (token == null || token.length() != 43) return Optional.empty();
        String digest = Credentials.digest(token);
        var user = db.sql("select user_id from ev_mvp.refresh_session where token_hash=?")
                .param(digest).query(Long.class).optional();
        if (user.isEmpty()) return Optional.empty();

        // Serialize all family changes for this account. Read again after any lock wait
        // so replay of an ancestor sees the latest committed successor.
        boolean active = lockAccount(user.get());
        var current = db.sql("""
                select id, family_id, user_id, revoked_at is not null, expires_at <= clock_timestamp()
                from ev_mvp.refresh_session where token_hash=? and user_id=? for update
                """).params(digest, user.get()).query((row, index) ->
                new Session(row.getObject(1, UUID.class), row.getObject(2, UUID.class),
                        row.getLong(3), row.getBoolean(4), row.getBoolean(5))).optional();
        if (!active) {
            current.ifPresent(this::revoke);
            return Optional.empty();
        }
        return current;
    }

    private boolean lockAccount(long id) {
        return db.sql("""
                select verified_at is not null and disabled_at is null
                from ev_mvp.app_user where id=? for update
                """).param(id).query(Boolean.class).optional().orElse(false);
    }

    private boolean hasRole(long id) {
        return !db.sql("select role from ev_mvp.user_role where user_id=? order by role for share")
                .param(id).query(String.class).list().isEmpty();
    }

    private void revoke(Session current) {
        db.sql("""
                update ev_mvp.refresh_session set revoked_at=clock_timestamp()
                where family_id=? and user_id=? and revoked_at is null
                """).params(current.family(), current.userId()).update();
    }

    private Grant issue(long userId, UUID family, UUID previous) {
        String token = Credentials.generate();
        UUID id = UUID.randomUUID();
        db.sql("""
                insert into ev_mvp.refresh_session(id,user_id,family_id,token_hash,expires_at)
                values (?,?,?,?,clock_timestamp()+interval '7 days')
                """).params(id, userId, family, Credentials.digest(token)).update();
        if (previous != null) {
            int changed = db.sql("""
                    update ev_mvp.refresh_session set revoked_at=clock_timestamp(), replaced_by=?
                    where id=? and family_id=? and user_id=? and revoked_at is null
                    """).params(id, previous, family, userId).update();
            if (changed != 1) throw new IllegalStateException("Session rotation failed");
        }
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var claims = JwtClaimsSet.builder().issuer(IdentitySecurity.ISSUER)
                .audience(List.of(IdentitySecurity.AUDIENCE)).subject(Long.toString(userId))
                .issuedAt(now).expiresAt(now.plusSeconds(600)).id(UUID.randomUUID().toString())
                .claim("token_use", "access").build();
        var header = JwsHeader.with(MacAlgorithm.HS256).type("JWT").build();
        var jwt = encoder.encode(JwtEncoderParameters.from(header, claims));
        return new Grant(jwt.getTokenValue(), jwt.getExpiresAt(), token);
    }
}
