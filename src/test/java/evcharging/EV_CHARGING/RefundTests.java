package evcharging.EV_CHARGING;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.payment.mock.MockCallbacks;
import evcharging.EV_CHARGING.payment.mock.MockGateway;
import evcharging.EV_CHARGING.refund.RefundWorker;
import evcharging.EV_CHARGING.request.CommandTransactions;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.event.ApplicationEventMulticaster;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class RefundTests extends PaymentFixture {
    private final ArrayDeque<MockCallbacks.SignedCallback> delayed = new ArrayDeque<>();

    private Gateway.ReturnRequest oneCancelled() {
        var order = payments.pay(driver, key(), reservation);
        var payment = gateway.lookup(order.charge().merchantRef()).orElseThrow();
        // A single lost interval is a SQL fixture, not an owner endpoint.
        assertThat(db.queryForObject("""
                select ev_mvp.cancel_items(id,'FIXTURE',first_start,first_start+interval '30 minutes')
                from ev_mvp.reservation where id=?
                """, Integer.class, reservation)).isOne();
        UUID ref = db.queryForObject("select merchant_ref from ev_mvp.refund where reservation_id=?",
                UUID.class, reservation);
        return new Gateway.ReturnRequest(ref, payment.paymentId(), 5001, "INR");
    }

    private Gateway provider(MockGateway.Mode mode) {
        var callbacks = new MockCallbacks(context.getBean(JsonMapper.class),
                message -> delayed.add((MockCallbacks.SignedCallback) message), secret);
        return new MockGateway(context.getBean(JdbcClient.class), context.getBean(CommandTransactions.class),
                callbacks, mode);
    }

    private String state() {
        return db.queryForObject("select state from ev_mvp.refund where reservation_id=?", String.class, reservation);
    }

    @Test
    void delayedCallbackRequestsLookupWithoutForgingLease() {
        var request = oneCancelled();
        var result = provider(MockGateway.Mode.CAPTURE).refund(request);
        var message = delayed.removeLast();
        context.publishEvent(new MockCallbacks.SignedCallback(message.body(), "00".repeat(32)));
        assertThat(receipts(request)).isZero();
        context.publishEvent(message);
        context.publishEvent(message);
        assertThat(receipts(request)).isOne();
        assertThat(state()).isEqualTo("PENDING");
        assertThat(gateway.lookupRefund(request.merchantRef())).contains(result);
        worker().sweep();
        settled(request);
        context.publishEvent(message);
        settled(request);
    }

    private int receipts(Gateway.ReturnRequest request) {
        return db.queryForObject("select count(*) from ev_mvp.gateway_event where object_ref=?",
                Integer.class, request.merchantRef().toString());
    }

    private RefundWorker worker() {
        return context.getBean(RefundWorker.class);
    }

    private void ready(Gateway.ReturnRequest request) {
        db.update("""
                update ev_mvp.outbox set next_run_at=now(), lease_until=case when lease_token is not null
                    then now()-interval '1 second' end
                where refund_id=(select id from ev_mvp.refund where merchant_ref=?)
                """, request.merchantRef());
    }

    private void settled(Gateway.ReturnRequest request) {
        var result = gateway.lookupRefund(request.merchantRef()).orElseThrow();
        assertThat(result.request()).isEqualTo(request);
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.outbox w join ev_mvp.refund r on r.id=w.refund_id
                where r.merchant_ref=? and r.state='SUCCEEDED' and r.gateway_refund_id=?
                    and w.done_at is not null and w.lease_token is null
                """, Integer.class, request.merchantRef(), result.refundId().toString())).isOne();
        assertThat(db.queryForObject("select sum(amount_paise) from ev_mock.refund where payment_id=?",
                Long.class, request.paymentId())).isEqualTo(request.amountPaise());
    }

    private AutoCloseable onRefund(Runnable action) {
        var bus = context.getBean("applicationEventMulticaster", ApplicationEventMulticaster.class);
        ApplicationListener<ApplicationEvent> listener = event -> {
            if (event instanceof PayloadApplicationEvent<?> payload
                    && payload.getPayload() instanceof MockCallbacks.SignedCallback callback
                    && callback.body().contains("REFUND_SUCCEEDED")) action.run();
        };
        bus.addApplicationListener(listener);
        return () -> bus.removeApplicationListener(listener);
    }

    @Test
    void lostAcknowledgementBacksOffThenOnlyLooksUp() throws Exception {
        var request = oneCancelled();
        try (var ignored = onRefund(() -> { throw new Gateway.Uncertain(); })) {
            worker().sweep();
        }
        assertThat(state()).isEqualTo("UNKNOWN");
        assertThat(db.queryForObject("""
                select w.lease_token is null and next_run_at>now() and next_run_at=r.next_check_at
                    and tries=1 and last_error='GATEWAY_UNCERTAIN'
                from ev_mvp.outbox w join ev_mvp.refund r on r.id=w.refund_id where merchant_ref=?
                """, Boolean.class, request.merchantRef())).isTrue();
        ready(request);
        try (var ignored = onRefund(() -> { throw new AssertionError("Unexpected refund resubmission"); })) {
            worker().sweep();
        }
        settled(request);
    }

    @Test
    void expiredFinisherCannotUseReplacementLease() throws Exception {
        var request = oneCancelled();
        var replacement = new AtomicReference<UUID>();
        try (var ignored = onRefund(() -> {
            ready(request);
            replacement.set(db.queryForObject("select lease_token from ev_mvp.claim_returns(1)", UUID.class));
        })) {
            worker().sweep();
        }
        assertThat(replacement.get()).isNotNull();
        assertThat(db.queryForObject("""
                select lease_token from ev_mvp.outbox w join ev_mvp.refund r on r.id=w.refund_id
                where r.merchant_ref=? and done_at is null
                """, UUID.class, request.merchantRef())).isEqualTo(replacement.get());
        assertThat(state()).isEqualTo("PENDING");
        ready(request);
        worker().sweep();
        settled(request);
    }

    @Test
    void sixWorkersOneRefund() throws Exception {
        var request = oneCancelled();
        var start = new CyclicBarrier(6);
        Callable<Boolean> run = () -> {
            start.await(10, TimeUnit.SECONDS);
            worker().sweep();
            return true;
        };
        try (var pool = Executors.newFixedThreadPool(6)) {
            for (var result : pool.invokeAll(Collections.nCopies(6, run), 25, TimeUnit.SECONDS)) {
                assertThat(result.get()).isTrue();
            }
        }
        settled(request);
        assertThat(receipts(request)).isOne();
        assertThat(db.queryForObject("""
                select tries from ev_mvp.outbox w join ev_mvp.refund r on w.refund_id=r.id where merchant_ref=?
                """, Integer.class, request.merchantRef())).isOne();
    }

    @Test
    void freshProcessRecoversProviderCommitAfterWorkerExit() throws Exception {
        var request = oneCancelled();
        runProcess("interrupt");
        assertThat(state()).isEqualTo("PENDING");
        assertThat(gateway.lookupRefund(request.merchantRef())).isPresent();
        ready(request);
        runProcess("recover");
        settled(request);
    }

    private void runProcess(String mode) throws Exception {
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m", RefundProcess.class.getName(), mode);
        var env = builder.environment();
        env.put("CLASSPATH", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
        env.put("REFUND_TEST_URL", postgres.getJdbcUrl());
        env.put("REFUND_TEST_USER", postgres.getUsername());
        env.put("REFUND_TEST_PASSWORD", postgres.getPassword());
        var process = builder.redirectErrorStream(true)
                .redirectOutput(Path.of("target", "refund-" + mode + ".log").toFile()).start();
        try {
            assertThat(process.waitFor(120, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as("child JVM %s", mode).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @Test
    void lateCaptureReturnsEveryPaiseOnBothLedgers() {
        long id = db.queryForObject("select ev_mvp.start_payment(?,?)", Long.class, driver.id(), reservation);
        var ref = db.queryForObject("select merchant_ref from ev_mvp.payment_order where id=?", UUID.class, id);
        var payment = provider(MockGateway.Mode.CAPTURE).pay(new Gateway.Charge(ref, id, 10002, "INR"));
        var message = delayed.removeLast();
        db.update("update public.payment_clock set decision=(select expires_at from ev_mvp.reservation where id=?)",
                reservation);
        context.publishEvent(message);
        restoreTime();
        assertThat(db.queryForObject("select state from ev_mvp.reservation where id=?", String.class, reservation))
                .isEqualTo("EXPIRED");
        worker().sweep();
        context.publishEvent(message);
        worker().sweep();
        assertThat(db.queryForObject("""
                select display_state='REFUNDED' and refunded_paise=10002 and outstanding_paise=0
                from ev_mvp.order_status where order_id=?
                """, Boolean.class, id)).isTrue();
        assertThat(db.queryForObject("""
                select count(*)=2 and sum(amount_paise)=10002 from ev_mock.refund where payment_id=?
                """, Boolean.class, payment.paymentId())).isTrue();
    }

    @Test
    void conflictingRefundAmountRequiresReviewWithoutAnotherTransfer() {
        var expected = oneCancelled();
        var actual = new Gateway.ReturnRequest(expected.merchantRef(), expected.paymentId(), 5000, "INR");
        var result = provider(MockGateway.Mode.CAPTURE).refund(actual);
        context.publishEvent(delayed.removeLast());
        assertThat(state()).isEqualTo("REVIEW");
        worker().sweep();
        assertThat(db.queryForObject("""
                select display_state='REFUND_REVIEW' and outstanding_paise=5001 and refunded_paise=0
                from ev_mvp.order_status where reservation_id=?
                """, Boolean.class, reservation)).isTrue();
        assertThat(gateway.lookupRefund(expected.merchantRef())).contains(result);
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.audit_event a join ev_mvp.refund r on r.id::text=a.resource_id
                where a.event_type='REFUND_MISMATCH' and r.merchant_ref=?
                """, Integer.class, expected.merchantRef())).isOne();
    }

    @Test
    void cancellationAtServiceStartPreservesStartedItem() {
        var order = payments.pay(driver, key(), reservation);
        db.update("update public.payment_clock set decision=(select first_start from ev_mvp.reservation where id=?)",
                reservation);
        assertThat(db.queryForObject("select ev_mvp.cancel_remaining(?,?)", Integer.class, driver.id(), reservation))
                .isOne();
        restoreTime();
        worker().sweep();
        assertThat(db.queryForList("""
                select i.state from ev_mvp.reservation_item i join ev_mvp.availability_interval a on a.id=i.interval_id
                where reservation_id=? order by a.starts_at
                """, String.class, reservation)).containsExactly("BOOKED", "CANCELLED");
        assertThat(db.queryForObject("select refunded_paise from ev_mvp.order_status where order_id=?",
                Long.class, order.id())).isEqualTo(5001);
    }

    @Test
    void restartAfterClaimBeforeDispatch() throws Exception {
        var request = oneCancelled();
        runProcess("claim");
        assertThat(gateway.lookupRefund(request.merchantRef())).isEmpty();
        assertThat(db.queryForObject("""
                select w.lease_token is not null from ev_mvp.outbox w join ev_mvp.refund r on r.id=w.refund_id
                where r.merchant_ref=?
                """,Boolean.class,request.merchantRef())).isTrue();
        ready(request);
        worker().sweep();
        settled(request);
    }

    @Test
    void disputedLineAndSuccessfulSibling() {
        var expected = oneCancelled();
        provider(MockGateway.Mode.CAPTURE).refund(new Gateway.ReturnRequest(expected.merchantRef(),
                expected.paymentId(),5000,"INR"));
        context.publishEvent(delayed.removeLast());
        db.queryForObject("select ev_mvp.cancel_remaining(?,?)",Integer.class,driver.id(),reservation);
        worker().sweep();
        assertThat(db.queryForObject("""
                select display_state='REFUND_REVIEW' and outstanding_paise=5001 and refunded_paise=5001
                from ev_mvp.order_status where reservation_id=?
                """,Boolean.class,reservation)).isTrue();
    }
}
