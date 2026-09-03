package evcharging.EV_CHARGING.payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

record DriverOrder(String orderId, String reservationId, String stationId, String stationName,
                   String chargerId, String chargerLabel, String connector, String supply, BigDecimal maxKw,
                   long tariffPaisePerKwh, Instant serverTime, Instant createdAt, Instant expiresAt,
                   String reservationState, String endReason, String paymentState, String displayState,
                   String currency, long totalPaise, Long paidPaise, Instant paidAt, long refundedPaise,
                   long outstandingPaise, List<Item> items) {

    record Item(String itemId, String intervalId, Instant startsAt, Instant endsAt, long feePaise,
                String state, String endReason, Instant interruptedAt, String refundState,
                Long refundPaise, String refundReason, Instant refundedAt) {}

    record History(List<DriverOrder> orders, String nextBefore) {}
}
