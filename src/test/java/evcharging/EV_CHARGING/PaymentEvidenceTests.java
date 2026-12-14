package evcharging.EV_CHARGING;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.payment.PaymentReconciliation;
import evcharging.EV_CHARGING.payment.mock.MockCallbacks;
import evcharging.EV_CHARGING.payment.mock.MockCallbacks.SignedCallback;
import evcharging.EV_CHARGING.payment.mock.MockGateway;
import evcharging.EV_CHARGING.request.CommandTransactions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentEvidenceTests extends PaymentFixture {
    private Gateway.Charge startOrder() {
        long id = db.queryForObject("select ev_mvp.start_payment(?,?)", Long.class, driver.id(), reservation);
        UUID ref = db.queryForObject("select merchant_ref from ev_mvp.payment_order where id=?", UUID.class, id);
        return new Gateway.Charge(ref, id, 10002, "INR");
    }

    private String state() {
        return db.queryForObject("select payment_state from ev_mvp.payment_order where reservation_id=?",
                String.class, reservation);
    }

    private SignedCallback sign(String body) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return new SignedCallback(body, HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8))));
    }

    private SignedCallback event(UUID id, Gateway.Payment payment) throws Exception {
        return sign(context.getBean(JsonMapper.class).writeValueAsString(Map.of(
                "eventId", id, "type", "PAYMENT_" + payment.status(), "account", "evcharge-mock",
                "sentAt", Instant.now(), "data", payment)));
    }

    @Test
    void rejectsForgeryThenAppliesGenuineEvent() throws Exception {
        var order = startOrder();
        var id = UUID.randomUUID();
        var valid = event(id, captured(order));
        context.publishEvent(sign(valid.body().replace("evcharge-mock", "foreign-provider")));
        context.publishEvent(sign(valid.body().replace("PAYMENT_CAPTURED", "PAYMENT_DECLINED")));
        context.publishEvent(sign(valid.body().replace("10002", "10002.5")));
        context.publishEvent(sign(valid.body().replace("\"paymentId\"", "\"missing\"")));
        context.publishEvent(sign(valid.body().replaceFirst("\"sentAt\":\"[^\"]+\"", "\"sentAt\":\"1970-01-01T00:00:00Z\"")));
        context.publishEvent(new SignedCallback(valid.body() + " ", valid.signature()));
        context.publishEvent(new SignedCallback(valid.body(), "00".repeat(32)));
        assertThat(state()).isEqualTo("PENDING");
        assertThat(db.queryForObject("select count(*) from ev_mvp.gateway_event where event_id=?",
                Integer.class, id.toString())).isZero();
        context.publishEvent(valid);
        assertThat(state()).isEqualTo("PAID");
    }

    private Gateway.Payment captured(Gateway.Charge charge) {
        return new Gateway.Payment(charge, UUID.randomUUID(), Gateway.Status.CAPTURED,
                databaseTime());
    }

    // Synthetic provider evidence uses the same clock as the durable mock ledger.
    private Instant databaseTime() {
        return db.queryForObject("select pg_catalog.clock_timestamp()", java.sql.Timestamp.class).toInstant();
    }

    private PaymentReconciliation worker() {
        return context.getBean(PaymentReconciliation.class);
    }

    private void due() {
        db.update("update ev_mvp.payment_order set next_check_at=now() where reservation_id=?", reservation);
    }

    private void deadline() {
        db.update("update public.payment_clock set decision=(select expires_at from ev_mvp.reservation where id=?)",
                reservation);
    }

    private void items(long id, String expected, int returns) {
        assertThat(db.queryForList("select state from ev_mvp.reservation_item where reservation_id=?",
                String.class, id)).containsExactly(expected, expected);
        assertThat(db.queryForObject("select count(*) from ev_mvp.refund where reservation_id=?",
                Integer.class, id)).isEqualTo(returns);
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.refund r join ev_mvp.outbox o on r.id=o.refund_id
                where r.reservation_id=? and r.state='PENDING' and r.amount_paise=5001 and o.done_at is null
                """, Integer.class, id)).isEqualTo(returns);
    }

    private String outcome(UUID id) {
        return db.queryForObject("select outcome from ev_mvp.gateway_event where event_id=?",
                String.class, id.toString());
    }

    @Test
    void synchronousMockSettlesWithNoPublicPay() {
        var order = payments.pay(driver, key(), reservation);
        assertThat(order.state()).isEqualTo("PAID");
        items(reservation, "BOOKED", 0);
    }

    @Test
    void repeatedEventPreservesFirstBodyAndAuditsChange() throws Exception {
        var payment = captured(startOrder());
        var id = UUID.randomUUID();
        var message = event(id, payment);
        race(() -> { context.publishEvent(message); return true; });
        context.publishEvent(sign(message.body() + " "));
        assertThat(outcome(id)).isEqualTo("APPLIED");
        assertThat(db.queryForObject("select body_hash from ev_mvp.gateway_event where event_id=?",
                String.class, id.toString())).isEqualTo(HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(message.body().getBytes(StandardCharsets.UTF_8))));
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.audit_event where event_type='EVENT_BODY_CHANGED' and resource_id=?
                """, Integer.class, id.toString())).isOne();
        items(reservation, "BOOKED", 0);
    }

    @Test
    void duplicateAfterDeadlineAndContradictionsCannotUndoPaid() throws Exception {
        var payment = captured(startOrder());
        context.publishEvent(event(UUID.randomUUID(), payment));
        deadline();
        var duplicate = UUID.randomUUID();
        context.publishEvent(event(duplicate, payment));
        assertThat(outcome(duplicate)).isEqualTo("DUPLICATE");
        var failure = UUID.randomUUID();
        context.publishEvent(event(failure, new Gateway.Payment(payment.charge(), payment.paymentId(),
                Gateway.Status.DECLINED, payment.recordedAt())));
        assertThat(outcome(failure)).isEqualTo("IGNORED");
        var second = UUID.randomUUID();
        context.publishEvent(event(second, captured(payment.charge())));
        assertThat(outcome(second)).isEqualTo("REVIEW");
        assertThat(state()).isEqualTo("PAID");
        assertThat(db.queryForObject("select gateway_payment_id from ev_mvp.payment_order where reservation_id=?",
                String.class, reservation)).isEqualTo(payment.paymentId().toString());
        items(reservation, "BOOKED", 0);
    }

    @Test
    void mismatchesRemainReviewAfterAbsenceOrDecline() throws Exception {
        var order = startOrder();
        var ref = order.merchantRef();
        for (var mismatch : List.of(new Gateway.Charge(UUID.randomUUID(), order.orderId(), 10002, "INR"),
                new Gateway.Charge(ref, order.orderId(), 1, "INR"),
                new Gateway.Charge(ref, order.orderId(), 10003, "INR"),
                new Gateway.Charge(ref, order.orderId(), 10002, "USD"),
                new Gateway.Charge(ref, order.orderId()+1, 10002, "INR"))) {
            var id = UUID.randomUUID();
            context.publishEvent(event(id, captured(mismatch)));
            assertThat(outcome(id)).isEqualTo("REVIEW");
        }
        var early = UUID.randomUUID();
        context.publishEvent(event(early, new Gateway.Payment(order, UUID.randomUUID(),
                Gateway.Status.CAPTURED, Instant.EPOCH)));
        assertThat(outcome(early)).isEqualTo("REVIEW");
        worker().check(ref);
        context.publishEvent(event(UUID.randomUUID(), new Gateway.Payment(order, UUID.randomUUID(),
                Gateway.Status.DECLINED, databaseTime())));
        assertThat(state()).isEqualTo("REVIEW");
        items(reservation, "ON_HOLD", 0);
    }

    @Test
    void absenceIsUncertainThenDeclineReleasesAndLaterMoneyIsOwed() throws Exception {
        var order = startOrder();
        due();
        worker().sweep();
        assertThat(state()).isEqualTo("UNKNOWN");
        assertThat(db.queryForObject("select next_check_at>now() from ev_mvp.payment_order where id=?",
                Boolean.class, order.orderId())).isTrue();
        assertThat(gateway.lookup(order.merchantRef())).isEmpty();
        items(reservation, "ON_HOLD", 0);
        context.publishEvent(event(UUID.randomUUID(), new Gateway.Payment(order, UUID.randomUUID(),
                Gateway.Status.DECLINED, databaseTime())));
        assertThat(state()).isEqualTo("FAILED");
        items(reservation, "CANCELLED", 0);
        context.publishEvent(event(UUID.randomUUID(), captured(order)));
        assertThat(state()).isEqualTo("PAID");
        items(reservation, "CANCELLED", 2);
    }

    private Gateway.Payment lostCallback(Gateway.Charge charge) {
        var provider = new MockGateway(context.getBean(JdbcClient.class), context.getBean(CommandTransactions.class),
                context.getBean(MockCallbacks.class), MockGateway.Mode.LOSE_REPLY);
        assertThatThrownBy(() -> provider.pay(charge)).isInstanceOf(Gateway.Uncertain.class);
        return gateway.lookup(charge.merchantRef()).orElseThrow();
    }

    @Test
    void scheduledLookupRecoversAfterWithdrawal() {
        var payment = lostCallback(startOrder());
        db.queryForObject("select ev_mvp.withdraw_checkout(?,?)", Integer.class, driver.id(), reservation);
        items(reservation, "CANCELLED", 0);
        due();
        worker().sweep();
        assertThat(state()).isEqualTo("PAID");
        items(reservation, "CANCELLED", 2);
        assertThat(db.queryForObject("select count(*) from ev_mvp.gateway_event where object_ref=?",
                Integer.class, payment.charge().merchantRef().toString())).isZero();
    }

    @Test
    void callbackRacingLookupReturnsLateMoneyWithoutTouchingSecondDriver() throws Exception {
        var payment = lostCallback(startOrder());
        var message = event(UUID.randomUUID(), payment);
        deadline();
        long next = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select interval_id from ev_mvp.reservation_item
                    where reservation_id=?),4)
                """, Long.class, user("DRIVER").id(), charger, reservation);
        var first = new AtomicBoolean(true);
        race(() -> {
            if (first.getAndSet(false)) context.publishEvent(message);
            else worker().check(payment.charge().merchantRef());
            return true;
        });
        assertThat(state()).isEqualTo("PAID");
        items(reservation, "EXPIRED", 2);
        items(next, "ON_HOLD", 0);
    }

    @Test
    void protectedDecisionWaitsAcrossDeadline() throws Exception {
        var message = event(UUID.randomUUID(), captured(startOrder()));
        try (var pool = Executors.newSingleThreadExecutor();
             var connection = context.getBean(javax.sql.DataSource.class).getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement(
                    "select pg_backend_pid() from ev_mvp.reservation where id=? for update")) {
                lock.setLong(1, reservation);
                var row = lock.executeQuery();
                assertThat(row.next()).isTrue();
                int blocker = row.getInt(1);
                var waiting = pool.submit(() -> context.publishEvent(message));
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                boolean blocked;
                do {
                    blocked = db.queryForObject("""
                            select exists(select from pg_stat_activity where datname=current_database()
                                and ? = any(pg_blocking_pids(pid)))
                            """, Boolean.class, blocker);
                } while (!blocked && System.nanoTime() < until);
                assertThat(blocked).isTrue();
                deadline();
                connection.commit();
                waiting.get(10, TimeUnit.SECONDS);
            } finally {
                connection.rollback();
            }
        }
        assertThat(state()).isEqualTo("PAID");
        items(reservation, "EXPIRED", 2);
    }

    @Test
    void differentOrdersCannotShareOneProviderPayment() throws Exception {
        var firstOrder = startOrder();
        hold();
        var secondOrder = startOrder();
        var payment = captured(secondOrder);
        var first = event(UUID.randomUUID(), new Gateway.Payment(firstOrder, payment.paymentId(),
                Gateway.Status.CAPTURED, payment.recordedAt()));
        var second = event(UUID.randomUUID(), payment);
        var choose = new AtomicBoolean();
        race(() -> {
            context.publishEvent(choose.getAndSet(true) ? first : second);
            return true;
        });
        assertThat(db.queryForList("select payment_state from ev_mvp.payment_order where id in (?,?)",
                String.class, firstOrder.orderId(), secondOrder.orderId())).containsExactlyInAnyOrder("PAID", "REVIEW");
        assertThat(db.queryForObject("select count(*) from ev_mvp.payment_order where gateway_payment_id=?",
                Integer.class, payment.paymentId().toString())).isOne();
    }

    @Test
    void deferredFailureRollsBackReceiptMoneyAndReturnsBeforeRedelivery() throws Exception {
        var id = UUID.randomUUID();
        var message = event(id, captured(startOrder()));
        deadline();
        // This disposable database deliberately rejects the outbox insert at COMMIT.
        db.execute("create table public.reject_delivery(enabled boolean)");
        db.update("insert into public.reject_delivery values(true)");
        db.execute("""
                create function public.reject_return() returns trigger language plpgsql as $$
                begin
                    if exists(select from public.reject_delivery where enabled) then
                        raise exception 'Injected outbox commit failure';
                    end if;
                    return new;
                end $$
                """);
        db.execute("""
                create constraint trigger reject_return after insert on ev_mvp.outbox
                deferrable initially deferred for each row execute function public.reject_return()
                """);
        try {
            assertThatThrownBy(() -> context.publishEvent(message))
                    .hasStackTraceContaining("Injected outbox commit failure");
        } finally {
            db.update("update public.reject_delivery set enabled=false");
        }
        assertThat(state()).isEqualTo("PENDING");
        items(reservation, "ON_HOLD", 0);
        assertThat(db.queryForObject("select count(*) from ev_mvp.gateway_event where event_id=?",
                Integer.class, id.toString())).isZero();
        context.publishEvent(message);
        assertThat(outcome(id)).isEqualTo("APPLIED");
        assertThat(state()).isEqualTo("PAID");
        items(reservation, "EXPIRED", 2);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={-1,0,1})
    void lookupAtFinalMicrosecond(int offset) {
        var payment = lostCallback(startOrder());
        db.update("""
                update public.payment_clock set decision=(select expires_at+?*interval '1 microsecond'
                from ev_mvp.reservation where id=?)
                """, offset, reservation);
        worker().check(payment.charge().merchantRef());
        assertThat(state()).isEqualTo("PAID");
        items(reservation,offset<0 ? "BOOKED" : "EXPIRED",offset<0 ? 0 : 2);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void allInvalidatedBeforeEvidence(boolean success) throws Exception {
        var order = startOrder();
        assertThat(db.queryForObject("select ev_mvp.cancel_items(?,'CLOSURE')",Integer.class,reservation)).isEqualTo(2);
        var observed = new Gateway.Payment(order, UUID.randomUUID(),
                success ? Gateway.Status.CAPTURED : Gateway.Status.DECLINED, databaseTime());
        var created = db.queryForObject("select created_at from ev_mvp.payment_order where id=?",
                java.sql.Timestamp.class, order.orderId()).toInstant();
        assertThat(observed.recordedAt()).as("Fixture evidence must follow database order creation")
                .isAfterOrEqualTo(created);
        context.publishEvent(event(UUID.randomUUID(), observed));
        items(reservation,"CANCELLED",success ? 2 : 0);
        assertThat(state()).isEqualTo(success ? "PAID" : "FAILED");
    }

    @Test
    void callbackAndTwoLookupsWithStaleDecline() throws Exception {
        var payment = lostCallback(startOrder());
        var callback = event(UUID.randomUUID(), payment);
        var decline = event(UUID.randomUUID(), new Gateway.Payment(payment.charge(),payment.paymentId(),
                Gateway.Status.DECLINED,payment.recordedAt()));
        var gate = new java.util.concurrent.CyclicBarrier(3);
        try (var workers = Executors.newFixedThreadPool(3)) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i=0; i<3; i++) {
                boolean signed = i==0;
                tasks.add(workers.submit(() -> {
                    gate.await(5,TimeUnit.SECONDS);
                    if (signed) context.publishEvent(callback);
                    else worker().check(payment.charge().merchantRef());
                    return true;
                }));
            }
            for (var task : tasks) task.get(15,TimeUnit.SECONDS);
        }
        context.publishEvent(decline);
        assertThat(state()).isEqualTo("PAID");
        items(reservation,"BOOKED",0);
    }
}
