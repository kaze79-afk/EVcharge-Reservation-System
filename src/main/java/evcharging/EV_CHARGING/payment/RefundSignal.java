package evcharging.EV_CHARGING.payment;

import java.time.Instant;

/** A verified notification inside the receipt transaction. Only a leased worker can settle it. */
public interface RefundSignal {
    String received(Gateway.Refund refund, Instant sentAt);
}
