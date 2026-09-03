package evcharging.EV_CHARGING.payment;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import evcharging.EV_CHARGING.request.CommandTransactions;
import org.springframework.stereotype.Service;

@Service
class PaymentResults {
    record Receipt(UUID id, Instant sentAt, Gateway.Evidence data, String hash) {}

    private final CommandTransactions transactions;
    private final PaymentEvidence evidence;

    private final RefundSignal refunds;

    PaymentResults(CommandTransactions transactions, PaymentEvidence evidence, RefundSignal refunds) {
        this.refunds = refunds;
        this.transactions = transactions;
        this.evidence = evidence;
    }

    void receive(Receipt receipt) {
        transactions.execute(() -> {
            if (evidence.claim(receipt)) {
                String outcome = switch (receipt.data()) {
                    case Gateway.Payment payment -> decide(payment.charge().merchantRef(), payment, receipt.sentAt());
                    case Gateway.Refund refund -> refunds.received(refund, receipt.sentAt());
                };
                evidence.finish(receipt.id(), outcome);
            }
            return null;
        });
    }

    void lookup(UUID expected, Gateway.Payment payment) {
        transactions.execute(() -> {
            evidence.boundWorkerWait();
            return decide(expected, payment, null);
        });
    }

    void uncertain(UUID ref) {
        transactions.execute(() -> {
            evidence.boundWorkerWait();
            evidence.nonpayment(ref, "UNKNOWN");
            evidence.backoff(ref);
            return null;
        });
    }

    private String decide(UUID ref, Gateway.Payment payment, Instant sentAt) {
        var order = evidence.lock(ref, payment.paymentId());
        var charge = payment.charge();
        if (order == null) return evidence.review(ref, payment, "UNKNOWN_REFERENCE");
        if (!ref.equals(charge.merchantRef()) || order.id() != charge.orderId()
                || order.amount() != charge.amountPaise() || !"INR".equals(charge.currency())) {
            return evidence.review(ref, payment, "ORDER_MISMATCH");
        }
        Instant recorded = payment.recordedAt().truncatedTo(ChronoUnit.MICROS);
        if (recorded.isBefore(order.created()) || recorded.isAfter(order.now().plusSeconds(5))
                || (sentAt != null && recorded.isAfter(sentAt.plusSeconds(5)))) {
            return evidence.review(ref, payment, "INCOMPATIBLE_TIME");
        }
        if (order.usedElsewhere()) return evidence.review(ref, payment, "PAYMENT_ID_REUSED");

        if (payment.status() == Gateway.Status.DECLINED) {
            if ("PAID".equals(order.state()) || "REVIEW".equals(order.state())) {
                evidence.audit(ref, payment, "DECLINE_AFTER_" + order.state());
                evidence.backoff(ref);
                return "IGNORED";
            }
            if ("FAILED".equals(order.state())) return "DUPLICATE";
            evidence.nonpayment(ref, "FAILED");
            return "APPLIED";
        }
        if (order.paymentId() != null && !order.paymentId().equals(payment.paymentId().toString())) {
            return evidence.review(ref, payment, "SECOND_CAPTURE");
        }
        if ("PAID".equals(order.state())) {
            return recorded.equals(order.paidAt()) ? "DUPLICATE" : evidence.review(ref, payment, "CAPTURE_TIME_CHANGED");
        }
        if ("FAILED".equals(order.state()) || "REVIEW".equals(order.state())) {
            evidence.audit(ref, payment, "CAPTURE_AFTER_" + order.state());
        }
        // V1 samples the clock after all locks and queues each unfulfilled line atomically.
        return evidence.capture(payment, recorded);
    }
}
