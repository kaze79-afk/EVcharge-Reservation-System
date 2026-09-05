package evcharging.EV_CHARGING.reporting;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.identity.ActorAccess;
import evcharging.EV_CHARGING.request.CommandTransactions;
import org.springframework.stereotype.Service;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Service
class ReportService {
    record Period(LocalDate from, LocalDate until) {
        Period {
            if (from.getYear() < 1 || until.getYear() > 9999 || !from.isBefore(until))
                throw new Failure(INVALID_REQUEST);
        }
    }

    record Report(String stationId, Period period, String zone, Instant asOf, String currency,
                  long paidOrders, BigInteger grossPaise, BigInteger returnedPaise, BigInteger netPaise,
                  BigInteger currentOutstandingPaise, long scheduledItems, long peakItems, List<Integer> peakTicks) {}

    private final CommandTransactions transactions;
    private final ActorAccess access;
    private final ReportRepository repository;

    ReportService(CommandTransactions transactions, ActorAccess access, ReportRepository repository) {
        this.transactions = transactions;
        this.access = access;
        this.repository = repository;
    }

    Report read(Actor actor, long station, Period period) {
        return transactions.execute(() -> {
            access.lockRole(actor, "STATION_OWNER");
            return repository.snapshot(actor.id(), station, period);
        });
    }
}
