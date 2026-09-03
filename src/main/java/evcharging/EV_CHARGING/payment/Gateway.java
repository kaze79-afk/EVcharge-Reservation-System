package evcharging.EV_CHARGING.payment;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Provider operations must run outside an application transaction. */
public interface Gateway {
    record Charge(UUID merchantRef, long orderId, long amountPaise, String currency) {}
    enum Status { CAPTURED, DECLINED }
    sealed interface Evidence permits Payment, Refund {
        String eventType();
        UUID reference();
    }
    record Payment(Charge charge, UUID paymentId, Status status, Instant recordedAt) implements Evidence {
        public String eventType() { return "PAYMENT_" + status; }
        public UUID reference() { return charge.merchantRef(); }
    }
    record ReturnRequest(UUID merchantRef, UUID paymentId, long amountPaise, String currency) {}
    record Refund(ReturnRequest request, UUID refundId, Instant recordedAt) implements Evidence {
        public String eventType() { return "REFUND_SUCCEEDED"; }
        public UUID reference() { return request.merchantRef(); }
    }

    class Rejected extends RuntimeException {}
    class Uncertain extends RuntimeException {}

    Payment pay(Charge charge);
    Optional<Payment> lookup(UUID merchantRef);
    Refund refund(ReturnRequest request);
    Optional<Refund> lookupRefund(UUID merchantRef);
}
