package evcharging.EV_CHARGING.payment;

import java.util.Map;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.identity.ActorAccess;
import evcharging.EV_CHARGING.request.CommandInput;
import evcharging.EV_CHARGING.request.CommandTransactions;
import evcharging.EV_CHARGING.request.ReplaySafeCommands;
import evcharging.EV_CHARGING.request.RequestIds;
import org.springframework.stereotype.Service;

@Service
class DriverOrders {
    private static final ReplaySafeCommands.Operation CANCEL =
            new ReplaySafeCommands.Operation("CANCEL_REMAINING", "DRIVER", "PAYMENT_ORDER", 200);
    private final ActorAccess access;
    private final CommandTransactions transactions;
    private final ReplaySafeCommands commands;
    private final DriverOrderRepository orders;

    DriverOrders(ActorAccess access, CommandTransactions transactions, ReplaySafeCommands commands,
                 DriverOrderRepository orders) {
        this.access = access;
        this.transactions = transactions;
        this.commands = commands;
        this.orders = orders;
    }

    DriverOrder detail(Actor actor, long id) {
        return transactions.execute(() -> {
            access.lockRole(actor, "DRIVER");
            return orders.detail(actor.id(), id);
        });
    }

    DriverOrder.History history(Actor actor, long before) {
        return transactions.execute(() -> {
            access.lockRole(actor, "DRIVER");
            return orders.history(actor.id(), before);
        });
    }

    DriverOrder cancel(Actor actor, long order, RequestIds ids) {
        return commands.execute(actor, CANCEL, ids,
                new CommandInput("/api/orders/" + order + "/cancel-remaining", Map.of()),
                () -> orders.cancel(actor.id(), order), id -> orders.detail(actor.id(), id)).body();
    }
}
