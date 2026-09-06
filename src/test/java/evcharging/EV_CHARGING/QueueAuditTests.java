package evcharging.EV_CHARGING;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.*;

import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.refund.RefundWorker;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

import static org.assertj.core.api.Assertions.*;

class QueueAuditTests extends PaymentFixture {
    @Test
    void claimCapAndLockedTaskRecovery() throws Exception {
        long group = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                where charger_id=? order by starts_at limit 104 offset 101),4)
                """,Long.class,driver.id(),charger,charger);
        payments.pay(driver,key(),group);
        assertThat(db.queryForObject("select ev_mvp.cancel_remaining(?,?)",Integer.class,driver.id(),group)).isEqualTo(104);
        var batch = db.queryForList("select id from ev_mvp.claim_returns(999)",Long.class);
        assertThat(batch).hasSize(100).doesNotHaveDuplicates();
        try (var connection = db.getDataSource().getConnection();
             var stmt = connection.createStatement();
             var pool = Executors.newFixedThreadPool(6)) {
            connection.setAutoCommit(false);
            var locked = stmt.executeQuery("""
                    select id from ev_mvp.outbox where lease_token is null and done_at is null limit 1 for update
                    """);
            assertThat(locked.next()).isTrue();
            long id = locked.getLong(1);
            var gate = new CyclicBarrier(6);
            var claims = new ArrayList<Future<Long>>();
            for (int i=0;i<6;i++) {
                claims.add(pool.submit(() -> {
                    gate.await(5,TimeUnit.SECONDS);
                    return db.queryForList("select id from ev_mvp.claim_returns(1)",Long.class)
                            .stream().findFirst().orElse(null);
                }));
            }
            var distinct = new HashSet<>(batch);
            for (var claim : claims) {
                Long task = claim.get(10,TimeUnit.SECONDS);
                if (task!=null) assertThat(distinct.add(task)).isTrue();
            }
            assertThat(distinct).hasSize(103).doesNotContain(id);
            connection.commit();
            assertThat(db.queryForList("select id from ev_mvp.claim_returns(100)",Long.class)).containsExactly(id);
        }
        // Simulate all claimants disappearing before dispatch. No task is eligible under a live lease.
        assertThat(db.queryForList("select id from ev_mvp.claim_returns(100)")).isEmpty();
        db.update("update ev_mvp.outbox set lease_until=now()-interval '1 second' where done_at is null");
        for (int i=0;i<7;i++) context.getBean(RefundWorker.class).sweep();
        assertThat(db.queryForObject("""
                select count(*) from ev_mvp.refund r join ev_mvp.outbox w on w.refund_id=r.id
                join ev_mock.refund m on m.merchant_ref=r.merchant_ref
                where r.reservation_id=? and w.done_at is not null and r.state='SUCCEEDED' and m.amount_paise=5001
                """, Integer.class,group)).isEqualTo(104);
    }

    @Test
    void rejectUnsupportedObligationsAndOverpayment() {
        long item = db.queryForObject("select min(id) from ev_mvp.reservation_item where reservation_id=?",
                Long.class,reservation);
        assertThatThrownBy(() -> db.queryForObject("select ev_mvp.queue_refund(?,?,'TEST')",Boolean.class,1,item))
                .isInstanceOf(DataAccessException.class);
        var order = payments.pay(driver,key(),reservation);
        long another = db.queryForObject("""
                select ev_mvp.hold_slots(?,?,array(select id from ev_mvp.availability_interval
                  where charger_id=? order by starts_at limit 1 offset 102),4)
                """,Long.class,driver.id(),charger,charger);
        long unpaid = db.queryForObject("select ev_mvp.start_payment(?,?)",Long.class,driver.id(),another);
        db.queryForObject("select ev_mvp.cancel_items(?,'TEST')",Integer.class,another);
        long cancelled = db.queryForObject("select id from ev_mvp.reservation_item where reservation_id=?",Long.class,another);
        for (long invalid : new long[]{unpaid,order.id()}) {
            assertThatThrownBy(() -> db.queryForObject("select ev_mvp.queue_refund(?,?,'TEST')",
                    Boolean.class,invalid,cancelled)).isInstanceOf(DataAccessException.class);
        }
        assertThatThrownBy(() -> db.queryForObject("select ev_mvp.queue_refund(?,?,'TEST')",Boolean.class,order.id(),item))
                .isInstanceOf(DataAccessException.class);
        db.queryForObject("select ev_mvp.cancel_remaining(?,?)",Integer.class,driver.id(),reservation);
        assertThat(db.queryForObject("select ev_mvp.queue_refund(?,?,'TEST')",Boolean.class,order.id(),item)).isFalse();
        assertThat(db.queryForObject("select count(*) from ev_mvp.refund where reservation_id=?",Integer.class,reservation))
                .isEqualTo(2);
        assertThatThrownBy(() -> db.update("update ev_mvp.refund set amount_paise=10 where item_id=?",item))
                .isInstanceOf(DataAccessException.class);
        var payment = gateway.lookup(order.charge().merchantRef()).orElseThrow();
        context.getBean(RefundWorker.class).sweep();
        assertThatThrownBy(() -> gateway.refund(new Gateway.ReturnRequest(UUID.randomUUID(),
                payment.paymentId(),1,"INR"))).isInstanceOf(Gateway.Rejected.class);
    }

    @Test
    void pendingRefundSurvivesRepeatedLookupOutage() {
        payments.pay(driver,key(),reservation);
        db.queryForObject("""
                select ev_mvp.cancel_items(id,'LOSS',first_start,first_start+interval '30 minutes')
                from ev_mvp.reservation where id=?
                """,Integer.class,reservation);
        var transport = new evcharging.EV_CHARGING.refund.PendingReturn();
        var interrupted = transport.worker(context);
        for (int i=1;i<=3;i++) {
            db.update("update ev_mvp.outbox set next_run_at=now() where done_at is null");
            interrupted.sweep();
            assertThat(db.queryForObject("""
                    select w.tries=? and w.next_run_at>now() and w.lease_token is null and r.state='UNKNOWN'
                    from ev_mvp.refund r join ev_mvp.outbox w on w.refund_id=r.id where r.reservation_id=?
                    """,Boolean.class,i,reservation)).isTrue();
        }
        // Provider eventually commits the pending transfer with its original reference.
        var result = gateway.refund(transport.accepted());
        context.getBean(RefundWorker.class).sweep();
        assertThat(db.queryForObject("select gateway_refund_id from ev_mvp.refund where reservation_id=?",
                String.class,reservation)).isEqualTo(result.refundId().toString());
    }
}
