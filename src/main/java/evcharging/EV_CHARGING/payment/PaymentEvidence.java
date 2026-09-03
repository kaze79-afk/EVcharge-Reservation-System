package evcharging.EV_CHARGING.payment;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

@Repository
class PaymentEvidence {
    record Order(long id, long amount, Instant created, String state, String paymentId,
                 Instant paidAt, Instant now, boolean usedElsewhere) {}

    private final JdbcClient db;
    private final JsonMapper json;

    PaymentEvidence(JdbcClient db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    void boundWorkerWait() {
        db.sql("set local lock_timeout='500ms'").update();
        db.sql("set local statement_timeout='5s'").update();
    }

    boolean claim(PaymentResults.Receipt receipt) {
        String id = receipt.id().toString();
        var data = receipt.data();
        String kind = data instanceof Gateway.Payment ? "payment" : "refund";
        int inserted = db.sql("""
                insert into ev_mvp.gateway_event(event_id,event_type,object_ref,body_hash,outcome,detail)
                values (?,?,?,?,'IGNORED',jsonb_build_object(?::text,?::jsonb,'sentAt',?::text))
                on conflict (event_id) do nothing
                """).params(id, data.eventType(), data.reference().toString(),
                receipt.hash(), kind, json.writeValueAsString(data), receipt.sentAt().toString()).update();
        if (inserted == 1) return true;

        // A competing insert may have committed while the previous statement waited.
        String hash = db.sql("select body_hash from ev_mvp.gateway_event where event_id=?")
                .param(id).query(String.class).single();
        if (!hash.equals(receipt.hash())) {
            db.sql("""
                    insert into ev_mvp.audit_event(event_type,resource_type,resource_id,detail)
                    values ('EVENT_BODY_CHANGED','GATEWAY_EVENT',?,
                        jsonb_build_object('newHash',?::text,?::text,?::jsonb))
                    """).params(id, receipt.hash(), kind, json.writeValueAsString(data)).update();
        }
        return false;
    }

    void finish(UUID id, String outcome) {
        db.sql("update ev_mvp.gateway_event set outcome=? where event_id=?").params(outcome, id.toString()).update();
    }

    Order lock(UUID ref, UUID paymentId) {
        // Two orders could report the same provider ID. Serialize that check before inventory locks.
        db.sql("select pg_advisory_xact_lock(hashtextextended(?::text, 8))")
                .param(paymentId.toString()).query((rs, n) -> true).single();
        boolean found = db.sql("select ev_mvp.lock_checkout(reservation_id) from ev_mvp.payment_order where merchant_ref=?")
                .param(ref).query((rs, n) -> true).optional().isPresent();
        if (!found) return null;
        return db.sql("""
                select id,total_paise,created_at,payment_state,gateway_payment_id,paid_at,clock_timestamp() as decision,
                       exists(select from ev_mvp.payment_order other where other.gateway_payment_id=?
                              and other.id<>o.id) as used
                from ev_mvp.payment_order o where merchant_ref=?
                """).params(paymentId.toString(), ref).query((rs, n) -> new Order(rs.getLong("id"),
                rs.getLong("total_paise"), rs.getTimestamp("created_at").toInstant(), rs.getString("payment_state"),
                rs.getString("gateway_payment_id"), rs.getTimestamp("paid_at") == null ? null :
                rs.getTimestamp("paid_at").toInstant(), rs.getTimestamp("decision").toInstant(), rs.getBoolean("used")))
                .single();
    }

    String capture(Gateway.Payment payment, Instant recorded) {
        var charge = payment.charge();
        String result = db.sql("select ev_mvp.apply_capture(?,?,?,?,?)").params(charge.merchantRef(),
                payment.paymentId().toString(), charge.amountPaise(), charge.currency(), Timestamp.from(recorded))
                .query(String.class).single();
        return switch (result) {
            case "DUPLICATE", "REVIEW" -> result;
            default -> "APPLIED";
        };
    }

    void nonpayment(UUID ref, String state) {
        db.sql("select ev_mvp.record_nonpayment(?,?)").params(ref, state).query(String.class).single();
    }

    String review(UUID ref, Gateway.Payment payment, String reason) {
        audit(ref, payment, reason);
        db.sql("""
                update ev_mvp.payment_order set payment_state='REVIEW'
                where merchant_ref=? and payment_state<>'PAID'
                """).param(ref).update();
        backoff(ref);
        return "REVIEW";
    }

    void audit(UUID ref, Gateway.Payment payment, String reason) {
        db.sql("""
                insert into ev_mvp.audit_event(event_type,resource_type,resource_id,detail)
                values (?, 'PAYMENT_REFERENCE', ?, ?::jsonb)
                """).params(reason, ref.toString(), json.writeValueAsString(payment)).update();
    }

    void backoff(UUID ref) {
        db.sql("""
                update ev_mvp.payment_order set next_check_at=statement_timestamp()+
                    case when payment_state='REVIEW' or created_at<statement_timestamp()-interval '1 hour'
                         then interval '5 minutes'
                         when created_at<statement_timestamp()-interval '1 minute' then interval '1 minute'
                         else interval '10 seconds' end
                where merchant_ref=? and payment_state in ('PENDING','UNKNOWN','REVIEW')
                """).param(ref).update();
    }
}
