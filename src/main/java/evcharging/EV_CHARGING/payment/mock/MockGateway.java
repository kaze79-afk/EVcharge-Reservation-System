package evcharging.EV_CHARGING.payment.mock;

import java.util.Optional;
import java.util.UUID;

import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.request.CommandTransactions;
import org.springframework.jdbc.core.simple.JdbcClient;

public class MockGateway implements Gateway {
    public enum Mode { CAPTURE, DECLINE, UNAVAILABLE, LOSE_REPLY }

    private final JdbcClient db;
    private final CommandTransactions transactions;
    private final MockCallbacks callbacks;
    private final Mode mode;

    public MockGateway(JdbcClient db, CommandTransactions transactions, MockCallbacks callbacks, Mode mode) {
        this.db = db;
        this.transactions = transactions;
        this.callbacks = callbacks;
        this.mode = mode;
    }

    @Override
    public Payment pay(Charge charge) {
        validate(charge.merchantRef(), charge.amountPaise(), charge.currency());
        if (charge.orderId() <= 0) throw new Rejected();
        var payment = transactions.execute(() -> {
            db.sql("""
                    insert into ev_mock.payment(merchant_ref,order_id,amount_paise,currency,status)
                    values (?,?,?,?,?) on conflict do nothing
                    """).params(charge.merchantRef(), charge.orderId(), charge.amountPaise(), charge.currency(),
                    mode == Mode.DECLINE ? "DECLINED" : "CAPTURED").update();
            // A concurrent winner becomes visible to this next READ COMMITTED statement.
            return payment(charge.merchantRef()).filter(p -> p.charge().equals(charge)).orElseThrow(Rejected::new);
        });
        return reply("PAYMENT_" + payment.status(), payment);
    }

    @Override
    public Optional<Payment> lookup(UUID merchantRef) {
        return transactions.execute(() -> payment(merchantRef));
    }

    private Optional<Payment> payment(UUID ref) {
        return db.sql("select * from ev_mock.payment where merchant_ref=?").param(ref)
                .query((rs, n) -> new Payment(new Charge(ref, rs.getLong("order_id"),
                        rs.getLong("amount_paise"), rs.getString("currency")), rs.getObject("payment_id", UUID.class),
                        Status.valueOf(rs.getString("status")), rs.getTimestamp("recorded_at").toInstant())).optional();
    }

    @Override
    public Refund refund(ReturnRequest request) {
        validate(request.merchantRef(), request.amountPaise(), request.currency());
        if (request.paymentId() == null) throw new Rejected();
        var result = transactions.execute(() -> {
            // Serialize even different refund references against the same captured budget.
            long captured = db.sql("""
                    select amount_paise from ev_mock.payment where payment_id=? and status='CAPTURED' for update
                    """).param(request.paymentId()).query(Long.class).optional().orElseThrow(Rejected::new);
            db.sql("""
                    insert into ev_mock.refund(merchant_ref,payment_id,amount_paise,currency)
                    select ?, ?, ?, ? where (select coalesce(sum(amount_paise),0)
                        from ev_mock.refund where payment_id=?) <= ?
                    on conflict (merchant_ref) do nothing
                    """).params(request.merchantRef(), request.paymentId(), request.amountPaise(), request.currency(),
                    request.paymentId(), captured - request.amountPaise()).update();
            return refundByRef(request.merchantRef()).filter(r -> r.request().equals(request)).orElseThrow(Rejected::new);
        });
        return reply("REFUND_SUCCEEDED", result);
    }

    @Override
    public Optional<Refund> lookupRefund(UUID merchantRef) {
        return transactions.execute(() -> refundByRef(merchantRef));
    }

    private Optional<Refund> refundByRef(UUID ref) {
        return db.sql("select * from ev_mock.refund where merchant_ref=?").param(ref)
                .query((rs, n) -> new Refund(new ReturnRequest(ref, rs.getObject("payment_id", UUID.class),
                        rs.getLong("amount_paise"), rs.getString("currency")), rs.getObject("refund_id", UUID.class),
                        rs.getTimestamp("recorded_at").toInstant())).optional();
    }

    private void validate(UUID ref, long amount, String currency) {
        if (ref == null || amount <= 0 || !"INR".equals(currency)) throw new Rejected();
        if (mode == Mode.UNAVAILABLE) throw new Uncertain();
    }

    private <T> T reply(String type, T evidence) {
        if (mode == Mode.LOSE_REPLY) throw new Uncertain();
        callbacks.publish(type, evidence);
        return evidence;
    }
}
