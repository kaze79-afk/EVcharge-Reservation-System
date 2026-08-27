package evcharging.EV_CHARGING.reservation;

import java.util.List;
import java.util.Map;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.identity.ActorAccess;
import evcharging.EV_CHARGING.request.CommandInput;
import evcharging.EV_CHARGING.request.CommandTransactions;
import evcharging.EV_CHARGING.request.ReplaySafeCommands;
import evcharging.EV_CHARGING.request.ReplaySafeCommands.Operation;
import evcharging.EV_CHARGING.request.ReplaySafeCommands.Result;
import evcharging.EV_CHARGING.request.RequestIds;
import org.springframework.stereotype.Service;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Service
class CheckoutService {
    private static final Operation HOLD = new Operation("HOLD_SLOTS", "DRIVER", "RESERVATION", 201);
    private static final Operation WITHDRAW = new Operation("WITHDRAW_CHECKOUT", "DRIVER", "RESERVATION", 200);
    private final ReplaySafeCommands commands;
    private final CommandTransactions transactions;
    private final ActorAccess access;
    private final CheckoutRepository repository;

    CheckoutService(ReplaySafeCommands commands, CommandTransactions transactions,
                    ActorAccess access, CheckoutRepository repository) {
        this.commands = commands;
        this.transactions = transactions;
        this.access = access;
        this.repository = repository;
    }

    Result<Checkout> hold(Actor actor, RequestIds ids, long charger, List<Long> slots, long version) {
        var input = new CommandInput("/api/checkouts", Map.of("chargerId", charger, "intervalIds", slots,
                "acceptedChargerVersion", version));
        try {
            return commands.execute(actor, HOLD, ids, input,
                    () -> repository.hold(actor.id(), charger, slots, version), id -> current(actor, id));
        } catch (CheckoutRepository.QuoteChanged changed) {
            // The rejected PostgreSQL transaction has rolled back. Read the latest public terms.
            throw new Failure(QUOTE_CHANGED, repository.replacement(charger));
        }
    }

    Checkout read(Actor actor, long id) {
        return transactions.execute(() -> {
            access.lockRole(actor, "DRIVER");
            return current(actor, id);
        });
    }

    private Checkout current(Actor actor, long id) {
        Checkout checkout = repository.read(actor.id(), id);
        if ("ON_HOLD".equals(checkout.state()) && !checkout.serverTime().isBefore(checkout.expiresAt())) {
            // The ID is authorized. Recheck state and the actual deadline under the database locks.
            repository.expire(id);
            return repository.read(actor.id(), id);
        }
        return checkout;
    }

    private static class NothingWithdrawn extends RuntimeException {}

    Checkout withdraw(Actor actor, RequestIds ids, long id) {
        var input = new CommandInput("/api/checkouts/" + id + "/withdraw", Map.of());
        try {
            return commands.execute(actor, WITHDRAW, ids, input, () -> {
                if (repository.withdraw(actor.id(), id) == 0) throw new NothingWithdrawn();
                return id;
            }, saved -> current(actor, saved)).body();
        } catch (NothingWithdrawn inactive) {
            // Roll back the unsuccessful key and audit. Commit any due expiry before returning 409.
            Checkout checkout = read(actor, id);
            throw new Failure("EXPIRED".equals(checkout.state()) ? CHECKOUT_EXPIRED : CHECKOUT_ENDED);
        }
    }
}
