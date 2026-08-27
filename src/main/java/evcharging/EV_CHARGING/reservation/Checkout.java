package evcharging.EV_CHARGING.reservation;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import evcharging.EV_CHARGING.request.ApiError;

record Checkout(String reservationId, String chargerId, String state, String endReason,
                Instant serverTime, Instant heldAt, Instant expiresAt, Instant endedAt,
                long acceptedChargerVersion, String connector, String supply, BigDecimal maxKw,
                long tariffPaisePerKwh, List<Item> items, long totalPaise) {

    record Item(String itemId, String intervalId, Instant startsAt, Instant endsAt,
                long feePaise, String state, String endReason) {}

    record ReplacementQuote(String chargerId, long chargerVersion, String connector, String supply,
                            BigDecimal maxKw, long feePaise, long tariffPaisePerKwh) implements ApiError.Recovery {}
}
