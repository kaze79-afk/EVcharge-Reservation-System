package evcharging.EV_CHARGING.stations;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.identity.ActorAccess;
import evcharging.EV_CHARGING.request.CommandInput;
import evcharging.EV_CHARGING.request.CommandTransactions;
import evcharging.EV_CHARGING.request.ReplaySafeCommands;
import evcharging.EV_CHARGING.request.ReplaySafeCommands.Operation;
import evcharging.EV_CHARGING.request.RequestIds;
import evcharging.EV_CHARGING.stations.ServiceChange.Confirmation;
import evcharging.EV_CHARGING.stations.ServiceChangeRepository.*;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import static evcharging.EV_CHARGING.request.ApiError.*;
import static evcharging.EV_CHARGING.stations.ServiceChange.Action.*;

@Service
class ServiceChangeService {
    private static final String OWNER = "STATION_OWNER";
    private static final Operation LIFT = new Operation("LIFT_RESTRICTION", OWNER, "RESTRICTION", 200);
    private final CommandTransactions transactions;
    private final ReplaySafeCommands commands;
    private final ActorAccess access;
    private final StationRepository stations;
    private final ServiceChangeRepository changes;
    private final JsonMapper json;
    private final SecretKey key;

    ServiceChangeService(CommandTransactions transactions, ReplaySafeCommands commands, ActorAccess access,
                         StationRepository stations, ServiceChangeRepository changes, JsonMapper json)
            throws GeneralSecurityException {
        this.transactions = transactions;
        this.commands = commands;
        this.access = access;
        this.stations = stations;
        this.changes = changes;
        this.json = json;
        this.key = KeyGenerator.getInstance("HmacSHA256").generateKey();
    }

    record Impact(long heldItems, long payStartedItems, long paidItems, long cancellations,
                  long interruptions, BigInteger refundPaise, BigInteger possibleRefundPaise) {}
    record Preview(String stationId, ServiceChange change, Instant asOf, Impact impact, String previewToken) {}
    record Receipt(StationService.Station station, StationService.Charger charger, Restriction restriction) {}
    private record Plan(String state, Timestamp now, Impact impact, String scope, String token) {}

    Dashboard dashboard(Actor actor, long station) {
        return transactions.execute(() -> {
            access.lockRole(actor, OWNER);
            return changes.dashboard(stations.station(actor.id(), station));
        });
    }

    Preview preview(Actor actor, long station, ServiceChange change) {
        change.validate(false);
        return transactions.execute(() -> {
            access.lockRole(actor, OWNER);
            Plan plan = inspect(actor.id(), station, change);
            return new Preview(Long.toString(station), change, plan.now.toInstant(), plan.impact, plan.token);
        });
    }

    Receipt confirm(Actor actor, long station, Confirmation request, RequestIds ids) {
        var change = request.change();
        change.validate(request.emergency());
        boolean rule = change.fromAt() != null;
        var operation = new Operation("CONFIRM_SERVICE_CHANGE", OWNER,
                rule ? "RESTRICTION" : change.unit() == null ? "STATION" : "CHARGER", 200);
        var input = new CommandInput("/api/owner/stations/" + station + "/changes",
                Map.of("confirmation", json.writeValueAsString(request)));
        return commands.execute(actor, operation, ids, input, () -> {
            Plan plan = inspect(actor.id(), station, change);
            String expected = request.emergency() ? plan.scope : plan.token;
            String supplied = request.previewToken().substring(0, expected.length());
            if (!MessageDigest.isEqual(HexFormat.of().parseHex(expected), HexFormat.of().parseHex(supplied)))
                throw new Failure(IMPACT_CHANGED);

            long target = change.unit() == null ? station : change.unit();
            int reviews = 0;
            if (rule || change.action().hard()) {
                var result = changes.restrict(actor.id(), station, change, plan.now);
                reviews = result.interruptions();
                // Locks protect rows, but time can still cross a service boundary during settlement.
                if (!request.emergency() && reviews != plan.impact.interruptions()) throw new Failure(IMPACT_CHANGED);
                if (rule) target = result.id();
            }
            switch (change.action()) {
                case EQUIPMENT -> changes.editEquipment(change);
                case HOURS -> {
                    stations.replaceHours(change.unit(), change.ticks());
                    changes.advanceHoursVersion(change.unit());
                }
                case RETIRE_HONOR, RETIRE_CLOSE, FINALIZE -> {
                    boolean honor = change.action() == RETIRE_HONOR && !plan.state.equals("DRAFT");
                    changes.retire(station, change.unit(), honor || reviews > 0 ? "RETIRING" : "RETIRED");
                }
                default -> { } // The restriction is the whole change.
            }
            changes.audit(actor.id(), station, json.writeValueAsString(Map.of("change", change,
                    "impact", plan.impact, "reviews", reviews, "emergency", request.emergency(),
                    "correlationId", ids.correlationId())));
            return target;
        }, id -> new Receipt(stations.station(actor.id(), station),
                change.unit() == null ? null : stations.charger(actor.id(), station, change.unit()),
                rule ? changes.restriction(station, id) : null)).body();
    }

    Restriction lift(Actor actor, long station, long restriction, long version, RequestIds ids) {
        var input = new CommandInput("/api/owner/stations/" + station + "/restrictions/" + restriction + "/lift",
                Map.of("version", version));
        return commands.execute(actor, LIFT, ids, input, () -> {
            // Scope is immutable. Recheck the version under the same parent locks as creation.
            stations.station(actor.id(), station);
            String unit = changes.restriction(station, restriction).chargerId();
            lockScope(actor.id(), station, unit == null ? null : Long.valueOf(unit));
            changes.lift(station, restriction, version);
            return restriction;
        }, id -> {
            stations.station(actor.id(), station);
            return changes.restriction(station, id);
        }).body();
    }

    private List<Unit> lockScope(long owner, long station, Long charger) {
        stations.lockStation(owner, station, charger == null);
        var units = changes.lockUnits(station, charger);
        if (charger != null && units.isEmpty()) throw new Failure(FORBIDDEN);
        return units;
    }

    private Plan inspect(long owner, long station, ServiceChange change) {
        var units = lockScope(owner, station, change.unit());
        // Separate READ COMMITTED statements observe the winner after any parent lock wait.
        var site = stations.station(owner, station);
        var unit = change.unit() == null ? null : stations.charger(owner, station, change.unit());
        var state = unit == null ? site.state() : unit.state();
        if (change.version() != (unit == null ? site.version() : unit.version())) throw new Failure(STALE_VERSION);
        boolean allowed = switch (change.action()) {
            case HOURS, EQUIPMENT -> site.state().equals("ACTIVE") && state.equals("ACTIVE");
            case RETIRE_HONOR -> state.equals("DRAFT") || state.equals("ACTIVE");
            case RETIRE_CLOSE -> !state.equals("RETIRED");
            case FINALIZE -> state.equals("RETIRING");
            default -> state.equals("ACTIVE") || state.equals("RETIRING");
        };
        if (!allowed) throw new Failure(CONFLICT);
        if (change.action() == EQUIPMENT && unit.connector().equals(change.connector())
                && unit.supply().equals(change.supply()) && unit.maxKw().compareTo(change.maxKw()) == 0)
            throw new Failure(CONFLICT);

        var now = changes.now();
        if (change.untilAt() != null && !Instant.parse(change.untilAt()).isAfter(now.toInstant()))
            throw new Failure(CONFLICT);
        var lines = changes.affected(station, change, now);
        if (change.action() == FINALIZE && !lines.isEmpty()) throw new Failure(CONFLICT);

        // Emergency approval can absorb new commitments, never a different target or configuration.
        String scope = sign(List.of(owner, station, change, site.version(), units));
        return new Plan(state, now, impact(lines, change.action().hard()), scope, scope + sign(List.of(scope, lines)));
    }

    private String sign(Object value) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(json.writeValueAsBytes(value)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private Impact impact(List<Line> lines, boolean hard) {
        long held = 0, pending = 0, current = 0;
        BigInteger owed = BigInteger.ZERO, possible = BigInteger.ZERO;
        for (Line line : lines) {
            if (!line.paid()) {
                held++;
                if (line.initiated()) {
                    pending++;
                    if (hard) possible = possible.add(BigInteger.valueOf(line.fee()));
                }
            } else if (hard) {
                if (line.started()) current++;
                else owed = owed.add(BigInteger.valueOf(line.fee()));
            }
        }
        return new Impact(held, pending, lines.size() - held, hard ? lines.size() - current : 0,
                current, owed, possible);
    }
}
