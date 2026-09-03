package evcharging.EV_CHARGING.refund;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.payment.RefundSignal;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Repository
class RefundWork implements RefundSignal {
    record Lease(long task, UUID token) {}
    record Line(long id, Gateway.ReturnRequest request, String state, Instant created, String providerId) {}

    private final JdbcClient db;
    private final JsonMapper json;

    RefundWork(JdbcClient db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    List<Lease> claim(int limit) {
        return db.sql("select id,lease_token from ev_mvp.claim_returns(?)").param(limit)
                .query((rs, n) -> new Lease(rs.getLong(1), rs.getObject(2, UUID.class))).list();
    }

    private Line line(long refund) {
        return db.sql("""
                select r.*, o.gateway_payment_id,o.currency from ev_mvp.refund r
                join ev_mvp.payment_order o on o.id=r.order_id
                where r.id=? and o.payment_state='PAID' for update of r
                """).param(refund).query((rs, n) -> new Line(refund,
                new Gateway.ReturnRequest(rs.getObject("merchant_ref", UUID.class),
                        UUID.fromString(rs.getString("gateway_payment_id")), rs.getLong("amount_paise"),
                        rs.getString("currency")), rs.getString("state"), rs.getTimestamp("created_at").toInstant(),
                rs.getString("gateway_refund_id"))).single();
    }

    // Acquire the outbox row before its refund on every path. The token alone is insufficient.
    Line current(Lease lease) {
        return db.sql("""
                select refund_id from ev_mvp.outbox where id=? and lease_token=? and done_at is null
                    and lease_until>clock_timestamp() for update
                """).params(lease.task(), lease.token()).query(Long.class).optional().map(this::line).orElse(null);
    }

    private boolean matches(Line line, Gateway.Refund result) {
        if (!line.request().equals(result.request()) || result.refundId() == null || result.recordedAt() == null
                || result.recordedAt().isBefore(line.created()) || result.recordedAt().isAfter(Instant.now().plusSeconds(5))
                || (line.providerId() != null && !line.providerId().equals(result.refundId().toString()))) return false;
        return !db.sql("""
                select exists(select from ev_mvp.refund where gateway_refund_id=? and id<>?)
                    or exists(select from ev_mvp.gateway_event where event_type='REFUND_SUCCEEDED'
                        and object_ref=? and outcome='APPLIED' and detail->'refund'->>'refundId'<>?)
                """).params(result.refundId().toString(), line.id(), line.request().merchantRef().toString(),
                result.refundId().toString()).query(Boolean.class).single();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public String received(Gateway.Refund refund, Instant sentAt) {
        var id = db.sql("""
                select w.refund_id from ev_mvp.outbox w join ev_mvp.refund r on r.id=w.refund_id
                where r.merchant_ref=? for update of w
                """).param(refund.reference()).query(Long.class).optional();
        if (id.isEmpty()) return "REVIEW";
        var line = line(id.get());
        if (!matches(line, refund) || refund.recordedAt().isAfter(sentAt.plusSeconds(5))) {
            db.sql("update ev_mvp.refund set state='REVIEW' where id=? and state<>'SUCCEEDED'")
                    .param(line.id()).update();
            return "REVIEW";
        }
        if ("SUCCEEDED".equals(line.state())) return "DUPLICATE";
        // Never borrow or replace the active lease. A fresh claim must consult the ledger.
        db.sql("update ev_mvp.outbox set next_run_at=clock_timestamp() where refund_id=? and done_at is null")
                .param(line.id()).update();
        return "APPLIED";
    }

    boolean dispatchable(Lease lease) {
        var line = current(lease);
        if (line == null || "SUCCEEDED".equals(line.state())) return false;
        boolean reported = db.sql("""
                select exists(select from ev_mvp.gateway_event where event_type='REFUND_SUCCEEDED'
                    and object_ref=? and outcome='APPLIED')
                """).param(line.request().merchantRef().toString()).query(Boolean.class).single();
        if (reported || "REVIEW".equals(line.state())) {
            retry(lease, "REVIEW", "VERIFY_BEFORE_DISPATCH");
            return false;
        }
        return true;
    }

    void complete(Lease lease, Gateway.Refund result) {
        var line = current(lease);
        if (line == null) return;
        if (result.refundId() != null) {
            db.sql("select pg_advisory_xact_lock(hashtextextended(?::text, 9))")
                    .param(result.refundId().toString()).query((rs, n) -> true).single();
        }
        if (!matches(line, result)) {
            db.sql("""
                    insert into ev_mvp.audit_event(event_type,resource_type,resource_id,detail)
                    values ('REFUND_MISMATCH','REFUND',?,?::jsonb)
                    """).params(Long.toString(line.id()), json.writeValueAsString(result)).update();
            retry(lease, "REVIEW", "REFUND_MISMATCH");
            return;
        }
        db.sql("select ev_mvp.finish_return(?,?,?)").params(lease.task(), lease.token(), result.refundId().toString())
                .query(Boolean.class).single();
    }

    void retry(Lease lease, String state, String reason) {
        // The conditional update fences stale failures as well as stale successes.
        db.sql("""
                with released as (
                    update ev_mvp.outbox set lease_token=null,lease_until=null,last_error=?,
                        next_run_at=clock_timestamp()+interval '1 second'*
                            case when ?='REVIEW' then 300 else least(300,5*(1 << least(tries,6))) end
                    where id=? and lease_token=? and lease_until>clock_timestamp() and done_at is null
                    returning refund_id,next_run_at
                )
                update ev_mvp.refund r set state=case when r.state='REVIEW' then r.state else ? end,
                    next_check_at=released.next_run_at from released
                where r.id=released.refund_id and r.state<>'SUCCEEDED'
                """).params(reason, state, lease.task(), lease.token(), state).update();
    }
}
