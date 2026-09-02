package evcharging.EV_CHARGING.payment;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile({"local", "test"})
public class PaymentReconciliation {
    private static final Logger log = LoggerFactory.getLogger(PaymentReconciliation.class);
    private final JdbcClient db;
    private final Gateway gateway;
    private final PaymentResults results;

    PaymentReconciliation(JdbcClient db, Gateway gateway, PaymentResults results) {
        this.db = db;
        this.gateway = gateway;
        this.results = results;
    }

    private record Due(long id, UUID ref, boolean attention) {}

    @Scheduled(cron = "${evcharge.payment.cron:*/10 * * * * *}")
    public void sweep() {
        // Use the orders_due partial index. Lookups are read-only, so overlapping workers are safe.
        var due = db.sql("""
                select id, merchant_ref, payment_state='REVIEW' or
                    created_at<statement_timestamp()-interval '1 hour' as attention
                from ev_mvp.payment_order where payment_state in ('PENDING','UNKNOWN','REVIEW')
                    and next_check_at<=statement_timestamp()
                order by next_check_at,id limit 32
                """).query((rs, n) -> new Due(rs.getLong("id"), rs.getObject("merchant_ref", UUID.class),
                rs.getBoolean("attention"))).list();
        for (var order : due) {
            if (order.attention()) log.warn("Payment order {} needs attention", order.id());
            try {
                check(order.ref());
            } catch (RuntimeException failure) {
                log.error("Payment lookup failed for order {}. Still due for retry.", order.id(), failure);
            }
        }
    }

    public void check(UUID ref) {
        // No transaction spans provider I/O. Absence cannot prove a decline.
        try {
            gateway.lookup(ref).ifPresentOrElse(payment -> results.lookup(ref, payment), () -> results.uncertain(ref));
        } catch (Gateway.Uncertain timeout) {
            results.uncertain(ref);
        }
    }
}
