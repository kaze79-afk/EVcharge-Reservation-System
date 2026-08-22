package evcharging.EV_CHARGING.request;

import java.util.Objects;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.identity.ActorAccess;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class ReplaySafeCommands {
    /** Define once per command, using server-owned labels only. */
    public record Operation(String name, String role, String resourceType, int successStatus) {
        public Operation {
            if (!name.matches("[A-Z][A-Z0-9_]{0,63}") || !resourceType.matches("[A-Z][A-Z0-9_]{0,63}")
                    || role.isBlank() || successStatus < 200 || successStatus >= 300) {
                throw new IllegalArgumentException("Invalid operation definition");
            }
        }
    }

    public record Result<T>(int status, T body, boolean replayed) {}

    private final CommandTransactions transactions;
    private final ActorAccess access;
    private final JdbcClient db;

    ReplaySafeCommands(CommandTransactions transactions, ActorAccess access, JdbcClient db) {
        this.transactions = transactions;
        this.access = access;
        this.db = db;
    }

    /**
     * The mutation must protect target ownership before writing. The reader must check
     * current resource ownership and return a DTO on both original and replay paths.
     */
    public <T> Result<T> execute(Actor actor, Operation operation, RequestIds ids, CommandInput input,
                                 LongSupplier mutate, LongFunction<T> readAuthorized) {
        return transactions.execute(() -> {
            int claimed = db.sql("""
                    insert into ev_mvp.api_request(actor_id, operation, request_key, request_hash)
                    values (?, ?, ?, ?) on conflict (actor_id, operation, request_key) do nothing
                    """).params(actor.id(), operation.name(), ids.key(), input.hash()).update();
            access.lockRole(actor, operation.role());

            if (claimed == 0) {
                long id = previousResult(actor, operation, ids, input);
                return new Result<>(200, Objects.requireNonNull(readAuthorized.apply(id)), true);
            }

            long id = mutate.getAsLong();
            int saved = db.sql("""
                    update ev_mvp.api_request set result_type=?, result_id=?, response_code=?
                    where actor_id=? and operation=? and request_key=? and result_id is null
                    """).params(operation.resourceType(), id, operation.successStatus(),
                    actor.id(), operation.name(), ids.key()).update();
            if (saved != 1) throw new IllegalStateException("Lost command claim");
            db.sql("""
                    insert into ev_mvp.audit_event(actor_id, event_type, resource_type, resource_id, detail)
                    values (?, ?, ?, ?, jsonb_build_object('correlationId', ?::text))
                    """).params(actor.id(), operation.name(), operation.resourceType(),
                    Long.toString(id), ids.correlationId()).update();
            return new Result<>(operation.successStatus(), Objects.requireNonNull(readAuthorized.apply(id)), false);
        });
    }

    private long previousResult(Actor actor, Operation operation, RequestIds ids, CommandInput input) {
        // A separate READ COMMITTED statement sees a winner that committed during the INSERT.
        return db.sql("""
                select request_hash, result_type, result_id, response_code from ev_mvp.api_request
                where actor_id=? and operation=? and request_key=?
                """).params(actor.id(), operation.name(), ids.key()).query((row, index) -> {
            if (!input.hash().equals(row.getString("request_hash"))) {
                throw new ApiError.Failure(ApiError.KEY_REUSED);
            }
            Long id = row.getObject("result_id", Long.class);
            if (id == null || !operation.resourceType().equals(row.getString("result_type"))
                    || row.getObject("response_code") == null) {
                throw new ApiError.Failure(ApiError.INTERNAL_ERROR);
            }
            return id;
        }).single();
    }
}
