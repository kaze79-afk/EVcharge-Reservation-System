package evcharging.EV_CHARGING;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.payment.PaymentService;
import evcharging.EV_CHARGING.payment.mock.MockCallbacks;
import evcharging.EV_CHARGING.payment.mock.MockGateway;
import evcharging.EV_CHARGING.request.ApiError;
import evcharging.EV_CHARGING.request.CommandTransactions;
import evcharging.EV_CHARGING.request.RequestIds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.event.ApplicationEventMulticaster;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentTests {
    private final TimeZone original = TimeZone.getDefault();
    private final PostgreSQLContainer postgres = new PostgreSQLContainer(EvChargingApplicationTests.POSTGRES)
            .withDatabaseName("payment_test").withPassword(UUID.randomUUID().toString());
    private ConfigurableApplicationContext context;
    private JdbcTemplate db;
    private PaymentService payments;
    private Gateway gateway;
    private Actor driver;
    private long charger;
    private long reservation;

    @BeforeAll
    void start(@TempDir Path inbox) {
        postgres.start();
        boot(inbox);
        // V1 functions explicitly search ev_mvp before pg_catalog. Only in this disposable database,
        // supply a controllable wall clock so equality and the service tick need no sleeps.
        db.execute("create table public.payment_clock(decision timestamptz)");
        db.update("insert into public.payment_clock values(null)");
        db.execute("""
                create function ev_mvp.clock_timestamp() returns timestamptz language sql volatile as
                $$ select coalesce((select decision from public.payment_clock), pg_catalog.clock_timestamp()) $$
                """);
    }

    @AfterEach
    void restoreTime() {
        db.update("update public.payment_clock set decision=null");
    }

    private void boot(Path inbox) {
        context = EvChargingApplicationTests.boot(postgres, inbox, "-", "-");
        db = context.getBean(JdbcTemplate.class);
        payments = context.getBean(PaymentService.class);
        gateway = context.getBean(Gateway.class);
    }

    @AfterAll
    void stop() {
        if (context != null) context.close();
        postgres.close();
        TimeZone.setDefault(original);
    }

    private Actor user(String role) {
        long id = db.queryForObject("""
                insert into ev_mvp.app_user(email,password_hash,display_name,verified_at)
                values (?, 'fixture', 'Test', now()) returning id
                """, Long.class, UUID.randomUUID() + "@example.test");
        db.update("insert into ev_mvp.user_role values (?,?)", id, role);
        return new Actor(id, Set.of(role));
    }

    @BeforeEach
    void hold() {
        driver = user("DRIVER");
        long station = db.queryForObject("""
                insert into ev_mvp.station(owner_id,name,address,locality,city,pin_code,support_phone,state)
                values (?,'Test','Road','Park','Pune','411001','1234567890','ACTIVE') returning id
                """, Long.class, user("STATION_OWNER").id());
        charger = db.queryForObject("""
                insert into ev_mvp.charger(station_id,physical_code,label,connector,supply,max_kw,fee_paise,
                                           tariff_paise_per_kwh,state,version)
                values (?,'A','First','CCS2','DC',60,5001,1800,'ACTIVE',4) returning id
                """, Long.class, station);
        db.update("insert into ev_mvp.charger_hours select ?,tick from ev_mvp.slot_template", charger);
        db.queryForObject("select ev_mvp.fill_calendar(?)", Integer.class, charger);
        reservation = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                    where charger_id=? order by starts_at limit 2 offset 96),4)
                """, Long.class, driver.id(), charger, charger);
    }

    private RequestIds key() {
        return new RequestIds(UUID.randomUUID(), UUID.randomUUID());
    }

    private <T> List<T> race(Callable<T> operation) throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<T> contender = () -> {
            barrier.await(5, TimeUnit.SECONDS);
            return operation.call();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var results = pool.invokeAll(List.of(contender, contender), 15, TimeUnit.SECONDS);
            return List.of(results.getFirst().get(), results.getLast().get());
        }
    }

    @Test
    void twoKeysFreezeOneOrderAndOneCharge() throws Exception {
        db.update("update ev_mvp.charger set fee_paise=9000,version=5 where id=?", charger);
        var callbacks = new AtomicInteger();
        List<PaymentService.Order> orders;
        try (var probe = observe(event -> callbacks.incrementAndGet())) {
            orders = race(() -> payments.pay(driver, key(), reservation));
        }
        assertThat(callbacks.get()).isOne();
        var order = orders.getFirst();
        assertThat(orders.getLast()).isEqualTo(order);
        assertThat(order.state()).isEqualTo("PENDING");
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.api_request where operation='START_PAYMENT'
                and actor_id=? and result_id=?
                """, Integer.class, driver.id(), order.id())).isEqualTo(2);
        assertThat(db.queryForObject("""
                select r.pay_started_at=o.created_at and o.next_check_at=o.created_at+interval '10 seconds'
                   and r.expires_at=r.held_at+interval '5 minutes'
                from ev_mvp.reservation r join ev_mvp.payment_order o on o.reservation_id=r.id where r.id=?
                """, Boolean.class, reservation)).isTrue();
        var payment = gateway.lookup(order.charge().merchantRef()).orElseThrow();
        assertThat(payment.charge()).isEqualTo(new Gateway.Charge(order.charge().merchantRef(), order.id(), 10002, "INR"));
        assertThat(db.queryForObject("select count(*) from ev_mock.payment where order_id=?",
                Integer.class, order.id())).isOne();
    }

    @Test
    void latePayExtendsOnlyOnceAndClampsToServiceStart() {
        db.update("""
                update public.payment_clock set decision=(select held_at+interval '4 minutes'
                    from ev_mvp.reservation where id=?)
                """, reservation);
        var order = payments.pay(driver, key(), reservation);
        assertThat(order.expiresAt()).isEqualTo(order.startedAt().plusSeconds(120));
        db.update("update public.payment_clock set decision=decision+interval '30 seconds'");
        assertThat(payments.pay(driver, key(), reservation)).isEqualTo(order);

        // Move the test clock to six minutes before the preceding tick.
        db.update("""
                update public.payment_clock set decision=(select first_start-interval '36 minutes'
                    from ev_mvp.reservation where id=?)
                """, reservation);
        // Use the same calendar, with a fresh group on this charger.
        long close = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                    where charger_id=? order by starts_at limit 1 offset 95),4)
                """, Long.class, driver.id(), charger, charger);
        db.update("update public.payment_clock set decision=decision+interval '4 minutes 30 seconds'");
        var clamped = payments.pay(driver, key(), close);
        assertThat(clamped.expiresAt()).isEqualTo(clamped.startedAt().plusSeconds(90));
        assertThat(db.queryForObject("select expires_at=first_start from ev_mvp.reservation where id=?",
                Boolean.class, close)).isTrue();
    }

    @Test
    void equalityRejectsPayWithoutOrderOrKey() {
        db.update("update public.payment_clock set decision=(select expires_at from ev_mvp.reservation where id=?)",
                reservation);
        assertThatThrownBy(() -> payments.pay(driver, key(), reservation))
                .isInstanceOf(ApiError.Failure.class).hasMessage("CONFLICT");
        assertThat(db.queryForObject("select count(*) from ev_mvp.payment_order where reservation_id=?",
                Integer.class, reservation)).isZero();
        assertThat(db.queryForObject("select count(*) from ev_mvp.api_request where actor_id=?",
                Integer.class, driver.id())).isZero();
    }

    @Test
    void requiresAllOriginalItemsButAllowsSalesPause() {
        // Only the second tick overlaps. A hard block on one item invalidates the entire group.
        db.update("""
                insert into ev_mvp.restriction(station_id,charger_id,kind,from_at,reason,created_by)
                select s.id,c.id,'OUTAGE',r.first_start+interval '30 minutes','fixture',s.owner_id
                from ev_mvp.reservation r join ev_mvp.charger c on c.id=r.charger_id
                join ev_mvp.station s on s.id=c.station_id where r.id=?
                """, reservation);
        assertThatThrownBy(() -> payments.pay(driver, key(), reservation)).hasMessage("CONFLICT");
        assertThat(db.queryForObject("select pay_started_at is null from ev_mvp.reservation where id=?",
                Boolean.class, reservation)).isTrue();
        db.update("update ev_mvp.restriction set kind='PAUSE_SALES' where charger_id=?", charger);
        var order = payments.pay(driver, key(), reservation);
        assertThat(gateway.lookup(order.charge().merchantRef())).isPresent();
    }

    @Test
    void checksOwnershipKeyAndCurrentRole() {
        var other = user("DRIVER");
        var ids = key();
        assertThatThrownBy(() -> payments.pay(other, ids, reservation)).hasMessage("NOT_FOUND");
        var original = payments.pay(driver, ids, reservation);
        assertThat(payments.pay(driver, ids, reservation)).isEqualTo(original);
        assertThatThrownBy(() -> payments.pay(driver, ids, reservation + 1)).hasMessage("KEY_REUSED");
        db.update("delete from ev_mvp.user_role where user_id=?", driver.id());
        assertThatThrownBy(() -> payments.pay(driver, ids, reservation)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void withdrawalBetweenCommitAndDispatchPreventsContact() throws Exception {
        var manager = context.getBean(ConfigurableTransactionManager.class);
        var committed = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var listener = new TransactionExecutionListener() {
            @Override
            public void afterCommit(TransactionExecution transaction, Throwable failure) {
                committed.countDown();
                try {
                    assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
            }
        };
        manager.addListener(listener);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending = pool.submit(() -> payments.pay(driver, key(), reservation));
            try {
                assertThat(committed.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(db.queryForObject("select count(*) from ev_mvp.payment_order where reservation_id=?",
                        Integer.class, reservation)).isOne();
                assertThat(db.queryForObject("select ev_mvp.withdraw_checkout(?,?)",
                        Integer.class, driver.id(), reservation)).isEqualTo(2);
            } finally {
                resume.countDown();
            }
            var order = pending.get(10, TimeUnit.SECONDS);
            assertThat(payments.pay(driver, key(), reservation)).isEqualTo(order);
            assertThat(gateway.lookup(order.charge().merchantRef())).isEmpty();
        } finally {
            manager.getTransactionExecutionListeners().remove(listener);
        }
    }

    private AutoCloseable observe(Consumer<MockCallbacks.SignedCallback> receive) {
        var bus = context.getBean("applicationEventMulticaster", ApplicationEventMulticaster.class);
        ApplicationListener<ApplicationEvent> listener = event -> {
            if (event instanceof PayloadApplicationEvent<?> payload
                    && payload.getPayload() instanceof MockCallbacks.SignedCallback callback) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                receive.accept(callback);
            }
        };
        bus.addApplicationListener(listener);
        return () -> bus.removeApplicationListener(listener);
    }

    @Test
    void lostReplyAndRestartPreserveBothLedgers(@TempDir Path inbox) throws Exception {
        var ids = key();
        PaymentService.Order order;
        try (var loss = observe(event -> { throw new Gateway.Uncertain(); })) {
            order = payments.pay(driver, ids, reservation);
        }
        var payment = gateway.lookup(order.charge().merchantRef()).orElseThrow();
        var request = new Gateway.ReturnRequest(UUID.randomUUID(), payment.paymentId(), 5001, "INR");
        assertThatThrownBy(() -> mock(MockGateway.Mode.LOSE_REPLY).refund(request))
                .isInstanceOf(Gateway.Uncertain.class);
        var refund = gateway.lookupRefund(request.merchantRef()).orElseThrow();

        context.close();
        boot(inbox);
        try (var unexpected = observe(event -> { throw new AssertionError("Replay contacted provider"); })) {
            assertThat(payments.pay(driver, ids, reservation)).isEqualTo(order);
            assertThat(payments.pay(driver, key(), reservation)).isEqualTo(order);
            assertThat(gateway.lookup(order.charge().merchantRef())).contains(payment);
            assertThat(gateway.lookupRefund(request.merchantRef())).contains(refund);
        }
        assertThat(gateway.refund(request)).isEqualTo(refund);
        assertThat(gateway.pay(order.charge())).isEqualTo(payment);
    }

    @Test
    void crashAfterProviderCommitDoesNotAuthorizeAnotherPay() throws Exception {
        class Crash extends RuntimeException {}
        var ids = key();
        try (var crash = observe(event -> { throw new Crash(); })) {
            assertThatThrownBy(() -> payments.pay(driver, ids, reservation)).isInstanceOf(Crash.class);
            var order = payments.pay(driver, ids, reservation);
            assertThat(payments.pay(driver, key(), reservation)).isEqualTo(order);
            assertThat(order.state()).isEqualTo("PENDING");
            assertThat(gateway.lookup(order.charge().merchantRef()).orElseThrow().status())
                    .isEqualTo(Gateway.Status.CAPTURED);
        }
    }

    private final byte[] secret = new SecureRandom().generateSeed(32);
    private final Deque<MockCallbacks.SignedCallback> delayed = new ArrayDeque<>();

    private Gateway mock(MockGateway.Mode mode) {
        var callbacks = new MockCallbacks(context.getBean(JsonMapper.class),
                event -> delayed.add((MockCallbacks.SignedCallback) event), secret);
        return new MockGateway(context.getBean(JdbcClient.class), context.getBean(CommandTransactions.class),
                callbacks, mode);
    }

    @Test
    void signsOriginalBytesAndAllowsDelayedReorderedDelivery() throws Exception {
        delayed.clear();
        var mock = mock(MockGateway.Mode.CAPTURE);
        var payment = mock.pay(new Gateway.Charge(UUID.randomUUID(), 100001, 25, "INR"));
        mock.refund(new Gateway.ReturnRequest(UUID.randomUUID(), payment.paymentId(), 25, "INR"));
        assertThat(delayed).hasSize(2);
        var json = context.getBean(JsonMapper.class);
        for (String type : List.of("REFUND_SUCCEEDED", "PAYMENT_CAPTURED")) {
            var event = delayed.removeLast();
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            assertThat(event.signature()).isEqualTo(HexFormat.of().formatHex(mac.doFinal(event.body().getBytes(UTF_8))));
            var body = json.readTree(event.body());
            assertThat(body.get("type").asString()).isEqualTo(type);
            assertThat(body.get("account").asString()).isEqualTo("evcharge-mock");
            assertThat(body.get("eventId").asString()).isNotBlank();
            assertThat(body.get("sentAt").asString()).isNotBlank();
            assertThat(body.get("data").toString()).contains(payment.paymentId().toString());
        }
    }

    @Test
    void declineIsStableAndUnavailableDoesNotCollect() {
        var input = new Gateway.Charge(UUID.randomUUID(), 100002, 50, "INR");
        assertThatThrownBy(() -> mock(MockGateway.Mode.UNAVAILABLE).pay(input)).isInstanceOf(Gateway.Uncertain.class);
        assertThat(gateway.lookup(input.merchantRef())).isEmpty();
        var declined = mock(MockGateway.Mode.DECLINE).pay(input);
        assertThat(declined.status()).isEqualTo(Gateway.Status.DECLINED);
        assertThat(gateway.pay(input)).isEqualTo(declined);
        assertThatThrownBy(() -> gateway.refund(new Gateway.ReturnRequest(
                UUID.randomUUID(), declined.paymentId(), 1, "INR"))).isInstanceOf(Gateway.Rejected.class);
    }

    @Test
    void differentReferencesRaceForOneOrder() throws Exception {
        var outcomes = race(() -> {
            try {
                return gateway.pay(new Gateway.Charge(UUID.randomUUID(), 100005, 150, "INR")).charge().merchantRef();
            } catch (Gateway.Rejected duplicate) {
                return new UUID(0, 0);
            }
        });
        assertThat(outcomes.stream().filter(ref -> ref.equals(new UUID(0, 0))).count()).isOne();
        assertThat(db.queryForObject("select count(*) from ev_mock.payment where order_id=100005",
                Integer.class)).isOne();
        UUID winner = outcomes.stream().filter(ref -> !ref.equals(new UUID(0, 0))).findFirst().orElseThrow();
        assertThat(gateway.lookup(winner).orElseThrow().charge().amountPaise()).isEqualTo(150);
    }

    @Test
    void fullyRefundedPaymentStillReplaysOriginalRefund() {
        var payment = gateway.pay(new Gateway.Charge(UUID.randomUUID(), 100006, Long.MAX_VALUE, "INR"));
        var request = new Gateway.ReturnRequest(UUID.randomUUID(), payment.paymentId(), Long.MAX_VALUE, "INR");
        var refund = gateway.refund(request);
        assertThat(gateway.refund(request)).isEqualTo(refund);
        assertThat(gateway.lookupRefund(request.merchantRef())).contains(refund);
        assertThatThrownBy(() -> gateway.refund(new Gateway.ReturnRequest(
                UUID.randomUUID(), payment.paymentId(), 1, "INR"))).isInstanceOf(Gateway.Rejected.class);
        assertThat(db.queryForObject("select sum(amount_paise) from ev_mock.refund where payment_id=?",
                java.math.BigDecimal.class, payment.paymentId())).isEqualByComparingTo(
                        java.math.BigDecimal.valueOf(Long.MAX_VALUE));
    }

    @Test
    void gatewayRejectsAmbientApplicationTransactionWithoutEffect() {
        var charge = new Gateway.Charge(UUID.randomUUID(), 100007, 150, "INR");
        var transactions = context.getBean(CommandTransactions.class);
        assertThatThrownBy(() -> transactions.execute(() -> gateway.pay(charge)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(gateway.lookup(charge.merchantRef())).isEmpty();
        var payment = gateway.pay(charge);
        var request = new Gateway.ReturnRequest(UUID.randomUUID(), payment.paymentId(), 50, "INR");
        assertThatThrownBy(() -> transactions.execute(() -> gateway.refund(request)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(gateway.lookupRefund(request.merchantRef())).isEmpty();
        assertThat(gateway.lookup(charge.merchantRef())).contains(payment);
    }

    @Test
    void rejectsChangedPaymentAndRefundTerms() throws Exception {
        var ref = UUID.randomUUID();
        var input = new Gateway.Charge(ref, 100003, 100, "INR");
        var captures = race(() -> gateway.pay(input));
        assertThat(captures.getFirst()).isEqualTo(captures.getLast());
        for (var changed : List.of(new Gateway.Charge(ref, 100003, 99, "INR"),
                new Gateway.Charge(ref, 100003, 100, "USD"), new Gateway.Charge(ref, 100004, 100, "INR"),
                new Gateway.Charge(UUID.randomUUID(), 100003, 100, "INR"))) {
            assertThatThrownBy(() -> gateway.pay(changed)).isInstanceOf(Gateway.Rejected.class);
        }
        UUID id = captures.getFirst().paymentId();
        UUID refundRef = UUID.randomUUID();
        var request = new Gateway.ReturnRequest(refundRef, id, 60, "INR");
        var refunds = race(() -> gateway.refund(request));
        assertThat(refunds.getFirst()).isEqualTo(refunds.getLast());
        assertThatThrownBy(() -> gateway.refund(new Gateway.ReturnRequest(refundRef, id, 30, "INR")))
                .isInstanceOf(Gateway.Rejected.class);
        assertThatThrownBy(() -> gateway.refund(new Gateway.ReturnRequest(refundRef, id, 60, "USD")))
                .isInstanceOf(Gateway.Rejected.class);

        var outcomes = race(() -> {
            try {
                gateway.refund(new Gateway.ReturnRequest(UUID.randomUUID(), id, 40, "INR"));
                return true;
            } catch (Gateway.Rejected exhausted) {
                return false;
            }
        });
        assertThat(outcomes).containsExactlyInAnyOrder(true, false);
        assertThat(db.queryForObject("select sum(amount_paise) from ev_mock.refund where payment_id=?",
                Long.class, id)).isEqualTo(100);
    }
}
