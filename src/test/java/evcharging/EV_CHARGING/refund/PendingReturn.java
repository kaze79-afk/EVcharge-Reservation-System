package evcharging.EV_CHARGING.refund;

import java.util.Optional;
import java.util.UUID;

import evcharging.EV_CHARGING.payment.Gateway;
import evcharging.EV_CHARGING.request.CommandTransactions;
import org.springframework.context.ApplicationContext;

/** Test transport accepts one request, loses the reply and temporarily cannot answer status queries. */
public final class PendingReturn implements Gateway {
    private ReturnRequest accepted;

    public RefundWorker worker(ApplicationContext context) {
        return new RefundWorker(context.getBean(CommandTransactions.class),context.getBean(RefundWork.class),this,100);
    }

    public ReturnRequest accepted() {
        return accepted;
    }

    public Refund refund(ReturnRequest request) {
        if (accepted != null) throw new AssertionError("Unexpected repeat dispatch");
        accepted = request;
        throw new Uncertain();
    }

    public Optional<Refund> lookupRefund(UUID ref) {
        if (accepted == null) return Optional.empty();
        throw new Uncertain();
    }

    public Payment pay(Charge charge) {
        throw new AssertionError("Unexpected Pay");
    }

    public Optional<Payment> lookup(UUID ref) {
        throw new AssertionError("Unexpected payment lookup");
    }
}
