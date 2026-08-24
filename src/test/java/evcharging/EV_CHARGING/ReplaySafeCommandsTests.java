package evcharging.EV_CHARGING;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.request.ApiError;
import evcharging.EV_CHARGING.request.CommandInput;
import evcharging.EV_CHARGING.request.CommandTransactions;
import evcharging.EV_CHARGING.request.ReplaySafeCommands;
import evcharging.EV_CHARGING.request.ReplaySafeCommands.Operation;
import evcharging.EV_CHARGING.request.ReplaySafeCommands.Result;
import evcharging.EV_CHARGING.request.RequestIds;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReplaySafeCommandsTests {
    private static final Operation CREATE = new Operation("CREATE_FIXTURE", "DRIVER", "FIXTURE", 201);
    private static final CommandInput INPUT = input("target/1", 3, List.of(2L, 1L));

    private final TimeZone original = TimeZone.getDefault();
    private final PostgreSQLContainer postgres = new PostgreSQLContainer(EvChargingApplicationTests.POSTGRES)
            .withDatabaseName("command_test").withPassword(UUID.randomUUID().toString());
    private ConfigurableApplicationContext context;
    private JdbcTemplate db;
    private ReplaySafeCommands commands;
    private Actor driver;
    private RequestIds ids;

    private record Item(long id, String state) {}

    @BeforeAll
    void start(@TempDir Path directory) {
        postgres.start();
        context = EvChargingApplicationTests.boot(postgres, directory);
        db = context.getBean(JdbcTemplate.class);
        commands = context.getBean(ReplaySafeCommands.class);
        db.execute("""
                create table public.fixture_action (
                    id bigint generated always as identity primary key,
                    owner_id bigint not null, state text not null default 'OPEN'
                )
                """);
        // Inject a real PostgreSQL error at commit, after all command writes have run.
        db.execute("""
                create function public.fixture_failure() returns trigger language plpgsql as $$
                declare code text := current_setting('fixture.fail_state', true);
                begin
                    if coalesce(code, '') <> '' then
                        raise exception 'fixture failure' using errcode = code;
                    end if;
                    return null;
                end;
                $$
                """);
        db.execute("""
                create constraint trigger fail_at_commit after insert on public.fixture_action
                deferrable initially deferred for each row execute function public.fixture_failure()
                """);
    }

    @AfterAll
    void stop() {
        if (context != null) context.close();
        postgres.close();
        TimeZone.setDefault(original);
    }

    @BeforeEach
    void setup() {
        driver = newActor();
        ids = new RequestIds(UUID.randomUUID(), UUID.randomUUID());
    }

    private Actor newActor() {
        long id = db.queryForObject("""
                insert into ev_mvp.app_user(email, password_hash, display_name, verified_at)
                values (?, 'fixture', 'Test', now()) returning id
                """, Long.class, UUID.randomUUID() + "@example.test");
        db.update("insert into ev_mvp.user_role values (?, 'DRIVER')", id);
        return new Actor(id, Set.of("DRIVER"));
    }

    private static CommandInput input(String target, long version, List<Long> values) {
        return new CommandInput(target, Map.of("version", version, "ids", CommandInput.distinctSortedIds(values)));
    }

    private long insert(Actor actor) {
        return db.queryForObject("insert into public.fixture_action(owner_id) values (?) returning id",
                Long.class, actor.id());
    }

    private Item read(Actor actor, long id) {
        return db.queryForObject("select owner_id, state from public.fixture_action where id=?", (row, index) -> {
            actor.requireOwner("DRIVER", row.getLong(1));
            return new Item(id, row.getString(2));
        }, id);
    }

    private Result<Item> submit(Actor actor, Operation operation, CommandInput input) {
        var delivery = new RequestIds(ids.key(), UUID.randomUUID());
        return commands.execute(actor, operation, delivery, input, () -> insert(actor), id -> read(actor, id));
    }

    private void assertCounts(int count) {
        assertThat(db.queryForObject("select count(*) from public.fixture_action where owner_id=?",
                Integer.class, driver.id())).isEqualTo(count);
        assertThat(db.queryForObject("select count(*) from ev_mvp.api_request where actor_id=?",
                Integer.class, driver.id())).isEqualTo(count);
        assertThat(db.queryForObject("select count(*) from ev_mvp.audit_event where actor_id=?",
                Integer.class, driver.id())).isEqualTo(count);
    }

    @Test
    void waitingDuplicateTakesOverAfterRollback() throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            var winner = new CompletableFuture<Result<Item>>();
            assertThatThrownBy(() -> commands.execute(driver, CREATE, ids, INPUT, () -> insert(driver), id -> {
                winner.completeAsync(() -> submit(driver, CREATE, INPUT), pool);
                awaitWaiter(db.queryForObject("select pg_backend_pid()", Integer.class));
                throw new ApiError.Failure(ApiError.CONFLICT);
            })).isInstanceOf(ApiError.Failure.class).hasMessage("CONFLICT");
            var created = winner.get(10, TimeUnit.SECONDS);
            assertThat(created.replayed()).isFalse();
            assertThat(created.status()).isEqualTo(201);
            assertThat(submit(driver, CREATE, INPUT).body()).isEqualTo(created.body());
            assertCounts(1);
        }
    }

    @Test
    void revocationWhileWaitingPreventsMutation() throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            var denied = context.getBean(TransactionTemplate.class).execute(status -> {
                db.update("delete from ev_mvp.user_role where user_id=?", driver.id());
                var pending = pool.submit(() -> commands.execute(driver, CREATE, ids, INPUT,
                        () -> { throw new AssertionError("Mutation ran after revocation"); },
                        id -> read(driver, id)));
                awaitWaiter(db.queryForObject("select pg_backend_pid()", Integer.class));
                return pending;
            });
            assertThatThrownBy(() -> denied.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(AccessDeniedException.class);
            assertCounts(0);
        }
    }

    private void awaitWaiter(int backend) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean waiting;
        do {
            waiting = db.queryForObject("""
                    select exists(select from pg_stat_activity where datname=current_database()
                      and ? = any(pg_blocking_pids(pid)))
                    """, Boolean.class, backend);
        } while (!waiting && System.nanoTime() < deadline);
        assertThat(waiting).as("second connection blocked on the transaction").isTrue();
    }

    @Test
    void disabledAccountCannotRecoverPrivateResultOrClaimAnotherKey() {
        submit(driver, CREATE, INPUT);
        db.update("update ev_mvp.app_user set disabled_at=now() where id=?", driver.id());
        for (var delivery : List.of(ids, new RequestIds(UUID.randomUUID(), UUID.randomUUID()))) {
            assertThatThrownBy(() -> commands.execute(driver, CREATE, delivery, INPUT,
                    () -> { throw new AssertionError("Disabled actor reached mutation"); },
                    id -> { throw new AssertionError("Disabled actor reached reader"); }))
                    .isInstanceOf(AccessDeniedException.class);
        }
        assertCounts(1);
    }

    @Test
    void concurrentDuplicateWaitsForCommit() throws Exception {
        var claimed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var backend = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> commands.execute(driver, CREATE, ids, INPUT, () -> {
                long id = insert(driver);
                backend.set(db.queryForObject("select pg_backend_pid()", Integer.class));
                claimed.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("No release");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return id;
            }, id -> read(driver, id)));
            assertThat(claimed.await(5, TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> submit(driver, CREATE, INPUT));
            try {
                awaitWaiter(backend.get());
                assertCounts(0);
            } finally {
                release.countDown();
            }
            var created = first.get(10, TimeUnit.SECONDS);
            var replay = second.get(10, TimeUnit.SECONDS);
            assertThat(created.status()).isEqualTo(201);
            assertThat(created.replayed()).isFalse();
            assertThat(replay.replayed()).isTrue();
            assertThat(replay.status()).isEqualTo(200);
            assertThat(replay.body()).isEqualTo(created.body());
            assertCounts(1);
            assertThat(db.queryForObject("""
                    select count(*) from ev_mvp.api_request r
                    join public.fixture_action f on f.id=r.result_id and f.owner_id=r.actor_id
                    join ev_mvp.audit_event a on a.actor_id=r.actor_id and a.resource_id=f.id::text
                    where r.actor_id=? and r.request_key=? and r.operation=a.event_type
                      and r.response_code=201 and r.result_type=a.resource_type
                      and a.detail=jsonb_build_object('correlationId',?::text)
                    """, Integer.class, driver.id(), ids.key(), ids.correlationId())).isOne();
        }
    }

    @Test
    void lostResponseReturnsCurrentAuthorizedState() {
        submit(driver, CREATE, INPUT); // The client lost this response.
        db.update("update public.fixture_action set state='ENDED' where owner_id=?", driver.id());
        var result = submit(driver, CREATE, input("target/1", 3, List.of(1L, 2L)));
        assertThat(result.replayed()).isTrue();
        assertThat(result.body().state()).isEqualTo("ENDED");
        assertCounts(1);
        db.update("update public.fixture_action set owner_id=? where id=?", newActor().id(), result.body().id());
        assertThatThrownBy(() -> submit(driver, CREATE, INPUT)).isInstanceOf(AccessDeniedException.class);
        db.update("delete from ev_mvp.user_role where user_id=?", driver.id());
        assertThatThrownBy(() -> commands.execute(driver, CREATE, ids, INPUT,
                () -> insert(driver), id -> "unchecked")).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void changedPayloadOrTargetConflictsButDifferentScopesAreIndependent() {
        var first = submit(driver, CREATE, INPUT);
        for (var changed : List.of(input("target/1", 4, List.of(1L, 2L)),
                input("target/2", 3, List.of(1L, 2L)), input("target/1", 3, List.of(1L, 4L)))) {
            assertThatThrownBy(() -> submit(driver, CREATE, changed))
                    .isInstanceOf(ApiError.Failure.class).hasMessage("KEY_REUSED");
        }
        assertThatThrownBy(() -> input("target/1", 3, List.of(1L, 1L)))
                .isInstanceOf(ApiError.Failure.class).hasMessage("INVALID_REQUEST");
        assertCounts(1);
        var other = submit(newActor(), CREATE, INPUT);
        assertThat(other.replayed()).isFalse();
        assertThat(other.body().id()).isNotEqualTo(first.body().id());
        var alternate = new Operation("SECOND_ACTION", "DRIVER", "FIXTURE", 201);
        assertThat(submit(driver, alternate, INPUT).replayed()).isFalse();
        assertCounts(2);
    }

    @Test
    void rollbackFreesClaimAndBusinessConflictIsNeverRetried() {
        var attempts = new AtomicInteger();
        assertThatThrownBy(() -> commands.execute(driver, CREATE, ids, INPUT, () -> insert(driver), id -> {
            attempts.incrementAndGet();
            throw new ApiError.Failure(ApiError.CONFLICT);
        })).isInstanceOf(ApiError.Failure.class).hasMessage("CONFLICT");
        assertThat(attempts.get()).isOne();
        assertCounts(0);
        assertThat(submit(driver, CREATE, INPUT).replayed()).isFalse();
        assertCounts(1);
    }

    private long attempt(List<Long> transactions, String failure) {
        transactions.add(db.queryForObject("select txid_current()", Long.class));
        db.queryForObject("select set_config('fixture.fail_state', ?, true)", String.class, failure);
        return insert(driver);
    }

    @Test
    void transientCommitErrorsUseFreshTransactions() {
        var transactions = new ArrayList<Long>();
        var failures = List.of("40001", "40P01", "");
        var result = commands.execute(driver, CREATE, ids, INPUT,
                () -> attempt(transactions, failures.get(transactions.size())), id -> read(driver, id));
        assertThat(transactions).hasSize(3).doesNotHaveDuplicates();
        assertThat(result.replayed()).isFalse();
        assertCounts(1);
        assertThat(submit(driver, CREATE, INPUT).body()).isEqualTo(result.body());
    }

    @Test
    void boundedRetryRollsBackEveryAttempt() {
        var transactions = new ArrayList<Long>();
        assertThatThrownBy(() -> commands.execute(driver, CREATE, ids, INPUT,
                () -> attempt(transactions, "40001"), id -> read(driver, id)))
                .isInstanceOf(ApiError.Failure.class).hasMessage("RETRY_EXHAUSTED");
        assertThat(transactions).hasSize(3).doesNotHaveDuplicates();
        assertCounts(0);
    }

    @Test
    void permanentDatabaseErrorIsNotRetried() {
        var transactions = new ArrayList<Long>();
        assertThatThrownBy(() -> commands.execute(driver, CREATE, ids, INPUT,
                () -> attempt(transactions, "23514"), id -> read(driver, id)))
                .hasRootCauseInstanceOf(java.sql.SQLException.class);
        assertThat(transactions).hasSize(1);
        assertCounts(0);
    }

    @Test
    void cannotRunInsideAnAmbientTransaction() {
        var nested = context.getBean(CommandTransactions.class);
        var outer = context.getBean(TransactionTemplate.class);
        assertThatThrownBy(() -> outer.executeWithoutResult(status -> nested.execute(() -> insert(driver))))
                .isInstanceOf(IllegalStateException.class);
        assertCounts(0);
    }
}
