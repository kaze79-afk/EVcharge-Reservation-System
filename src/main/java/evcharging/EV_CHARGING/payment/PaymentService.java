package evcharging.EV_CHARGING.payment;

import java.time.Instant;
import java.util.Map;
import java.util.function.LongSupplier;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.identity.ActorAccess;
import evcharging.EV_CHARGING.request.CommandInput;
import evcharging.EV_CHARGING.request.CommandTransactions;
import evcharging.EV_CHARGING.request.ReplaySafeCommands;
import evcharging.EV_CHARGING.request.RequestIds;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile({"local", "test"})
public class PaymentService {
    public record Order(long id, long reservationId, String state, Instant startedAt, Instant expiresAt,
                        Gateway.Charge charge) {}

    private static final ReplaySafeCommands.Operation PAY =
            new ReplaySafeCommands.Operation("START_PAYMENT", "DRIVER", "PAYMENT_ORDER", 200);
    private final ReplaySafeCommands commands;
    private final CommandTransactions transactions;
    private final ActorAccess access;
    private final PaymentOrders orders;
    private final Gateway gateway;
    private final PaymentResults results;

    PaymentService(ReplaySafeCommands commands, CommandTransactions transactions, ActorAccess access,
                   PaymentOrders orders, Gateway gateway, PaymentResults results) {
        this.commands = commands;
        this.transactions = transactions;
        this.access = access;
        this.orders = orders;
        this.gateway = gateway;
        this.results = results;
    }

    public Order pay(Actor actor, RequestIds ids, long reservation) {
        // Private to this invocation. A transaction retry must recompute creation under the lock.
        class Start implements LongSupplier {
            boolean created;

            public long getAsLong() {
                orders.lockOwned(actor.id(), reservation);
                created = !orders.hasOrder(reservation);
                return orders.start(actor.id(), reservation);
            }
        }
        var start = new Start();
        var result = commands.execute(actor, PAY, ids, new CommandInput("reservation/" + reservation, Map.of()),
                start, id -> orders.read(actor.id(), id));
        if (result.replayed() || !start.created) return result.body();

        return dispatch(actor, result.body());
    }

    private Order dispatch(Actor actor, Order order) {
        var current = transactions.execute(() -> {
            access.lockRole(actor, "DRIVER");
            orders.lockOwned(actor.id(), order.reservationId());
            var latest = orders.read(actor.id(), order.id());
            return new Dispatch(latest, "PENDING".equals(latest.state()) && orders.eligible(latest.reservationId()));
        });
        if (current.allowed()) {
            try {
                gateway.pay(current.order().charge());
            } catch (Gateway.Uncertain lostReply) {
                results.uncertain(current.order().charge().merchantRef());
            }
            // A synchronous callback may already have settled the order.
            return transactions.execute(() -> {
                access.lockRole(actor, "DRIVER");
                return orders.read(actor.id(), order.id());
            });
        }
        return current.order();
    }

    private record Dispatch(Order order, boolean allowed) {}
}
