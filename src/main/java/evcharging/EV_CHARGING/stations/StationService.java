package evcharging.EV_CHARGING.stations;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.inventory.CalendarStore;
import evcharging.EV_CHARGING.request.CommandInput;
import evcharging.EV_CHARGING.request.ReplaySafeCommands;
import evcharging.EV_CHARGING.request.ReplaySafeCommands.Operation;
import evcharging.EV_CHARGING.request.ReplaySafeCommands.Result;
import evcharging.EV_CHARGING.request.RequestIds;
import evcharging.EV_CHARGING.stations.StationInputs.Site;
import evcharging.EV_CHARGING.stations.StationInputs.Unit;
import org.springframework.stereotype.Service;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Service
class StationService {
    private static final String OWNER = "STATION_OWNER";
    private static final Operation ACTIVATE_SITE = new Operation("ACTIVATE_STATION", OWNER, "STATION", 200);
    private static final Operation ACTIVATE_UNIT = new Operation("ACTIVATE_CHARGER", OWNER, "CHARGER", 200);
    private static final Operation CREATE_SITE = new Operation("CREATE_STATION", OWNER, "STATION", 201);
    private static final Operation EDIT_SITE = new Operation("EDIT_STATION", OWNER, "STATION", 200);
    private static final Operation CREATE_UNIT = new Operation("CREATE_CHARGER", OWNER, "CHARGER", 201);
    private static final Operation EDIT_UNIT = new Operation("EDIT_CHARGER", OWNER, "CHARGER", 200);

    record Station(String id, String name, String address, String locality, String city,
                   String pinCode, String supportPhone, String zone, String state, long version) {}
    record Charger(String id, String stationId, String physicalCode, String label, String connector,
                   String supply, BigDecimal maxKw, long feePaise, long tariffPaisePerKwh,
                   List<Long> ticks, String state, long version) {}

    private final StationRepository repository;
    private final ReplaySafeCommands commands;

    private final CalendarStore calendar;

    StationService(StationRepository repository, ReplaySafeCommands commands, CalendarStore calendar) {
        this.repository = repository;
        this.commands = commands;
        this.calendar = calendar;
    }

    Result<Station> activateStation(Actor actor, RequestIds ids, long id, long version) {
        var input = new CommandInput("/api/owner/stations/" + id + "/activate", Map.of("version", version));
        return commands.execute(actor, ACTIVATE_SITE, ids, input, () -> {
            repository.lockStation(actor.id(), id, true);
            Station current = station(actor, id);
            if (current.version() != version) throw new Failure(STALE_VERSION);
            if (!current.state().equals("DRAFT")) throw new Failure(CONFLICT);
            repository.activateStation(id);
            return id;
        }, saved -> station(actor, saved));
    }

    Result<Charger> activateCharger(Actor actor, RequestIds ids, long station, long id, long version) {
        String target = "/api/owner/stations/" + station + "/chargers/" + id + "/activate";
        return commands.execute(actor, ACTIVATE_UNIT, ids, new CommandInput(target, Map.of("version", version)), () -> {
            String parent = repository.lockStation(actor.id(), station, false);
            repository.lockCharger(station, id);
            Charger current = charger(actor, station, id);
            if (current.version() != version) throw new Failure(STALE_VERSION);
            if (!parent.equals("ACTIVE") || !current.state().equals("DRAFT") || current.ticks().isEmpty()) {
                throw new Failure(CONFLICT);
            }
            calendar.prepare(id);
            repository.activateCharger(id);
            return id;
        }, saved -> charger(actor, station, saved));
    }

    Station station(Actor actor, long id) {
        return repository.station(actor.id(), id);
    }

    Charger charger(Actor actor, long station, long id) {
        return repository.charger(actor.id(), station, id);
    }

    private CommandInput input(String collection, Long id, Long version, Map<String, Object> fields) {
        if ((id == null) != (version == null)) throw new Failure(INVALID_REQUEST);
        if (id == null) return new CommandInput(collection, fields);
        var values = new HashMap<>(fields);
        values.put("version", version);
        return new CommandInput(collection + "/" + id, values);
    }

    Result<Station> saveStation(Actor actor, RequestIds ids, Long id, Site body) {
        var input = input("/api/owner/stations", id, body.version(), body.fields());
        return commands.execute(actor, id == null ? CREATE_SITE : EDIT_SITE, ids, input, () -> {
            if (id == null) return repository.insertStation(actor.id(), body);
            repository.lockStation(actor.id(), id, true);
            Station current = station(actor, id);
            if (current.version() != body.version()) throw new Failure(STALE_VERSION);
            if (!current.state().equals("DRAFT")) throw new Failure(CONFLICT);
            repository.updateStation(id, body);
            return id;
        }, saved -> station(actor, saved));
    }

    Result<Charger> saveCharger(Actor actor, RequestIds ids, long station, Long id, Unit body) {
        var input = input("/api/owner/stations/" + station + "/chargers", id, body.version(), body.fields());
        return commands.execute(actor, id == null ? CREATE_UNIT : EDIT_UNIT, ids, input, () -> {
            String parent = repository.lockStation(actor.id(), station, false);
            if (!parent.equals("DRAFT") && !parent.equals("ACTIVE")) throw new Failure(CONFLICT);
            if (id == null) {
                long created = repository.insertCharger(station, body);
                repository.replaceHours(created, body.ticks());
                return created;
            }

            repository.lockCharger(station, id);
            // Read hours in a fresh statement after any wait on the charger.
            Charger current = charger(actor, station, id);
            if (current.version() != body.version()) throw new Failure(STALE_VERSION);
            if (!current.physicalCode().equals(body.physicalCode())) throw new Failure(CONFLICT);
            boolean hoursChanged = !current.ticks().equals(body.ticks());
            if (!current.state().equals("DRAFT")) {
                if (!current.state().equals("ACTIVE") || !parent.equals("ACTIVE") || hoursChanged
                        || !current.connector().equals(body.connector()) || !current.supply().equals(body.supply())
                        || current.maxKw().compareTo(body.maxKw()) != 0) throw new Failure(CONFLICT);
            }
            repository.updateCharger(id, body);
            if (hoursChanged) repository.replaceHours(id, body.ticks());
            return id;
        }, saved -> charger(actor, station, saved));
    }
}
