package evcharging.EV_CHARGING.inventory;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;

import jakarta.validation.constraints.*;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Service;

import static evcharging.EV_CHARGING.request.ApiError.*;
import static org.springframework.format.annotation.DateTimeFormat.ISO.*;

@Service
class DiscoveryService {
    static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

    enum Mode { PARTIAL, FULL }
    enum Sort { NAME, FEE, TARIFF, POWER }

    record Filters(@Size(max = 150) String q, String connector, @Pattern(regexp = "AC|DC") String supply,
                   @Positive BigDecimal minKw, @PositiveOrZero Long maxFeePaise,
                   @PositiveOrZero Long maxTariffPaisePerKwh) {}

    record Page(int page, int size) {
        Page {
            if (page < 0 || size < 1 || size > 50) throw new Failure(INVALID_REQUEST);
        }

        long offset() {
            return (long) page * size;
        }
    }

    record Dates(@DateTimeFormat(iso = DATE) LocalDate date,
                 @DateTimeFormat(pattern = "uuuu-MM-dd'T'HH:mm") LocalDateTime from,
                 @DateTimeFormat(pattern = "uuuu-MM-dd'T'HH:mm") LocalDateTime until,
                 Integer durationMinutes, String zone) {
        Range resolve(Instant now) {
            LocalDate today = now.atZone(ZONE).toLocalDate();
            if (zone != null && !ZONE.getId().equals(zone)) throw new Failure(INVALID_REQUEST);
            if (from == null) {
                if (until != null || durationMinutes != null) throw new Failure(INVALID_REQUEST);
                LocalDate day = date == null ? today : date;
                if (day.isBefore(today) || !day.isBefore(today.plusDays(7))) throw new Failure(INVALID_REQUEST);
                return new Range(now, day.atStartOfDay(), day.plusDays(1).atStartOfDay());
            }
            if (date != null || !onGrid(from) || from.isBefore(today.atStartOfDay())
                    || !from.isBefore(today.plusDays(7).atStartOfDay())) throw new Failure(INVALID_REQUEST);
            LocalDateTime end = until;
            if (durationMinutes != null) {
                if (durationMinutes <= 0 || durationMinutes > 7 * 1440 || durationMinutes % 30 != 0) {
                    throw new Failure(INVALID_REQUEST);
                }
                end = from.plusMinutes(durationMinutes);
                if (until != null && !end.equals(until)) throw new Failure(INVALID_REQUEST);
            }
            if (end == null || !onGrid(end) || !from.isBefore(end) || end.isAfter(today.plusDays(7).atStartOfDay())) {
                throw new Failure(INVALID_REQUEST);
            }
            return new Range(now, from, end);
        }

        private boolean onGrid(LocalDateTime time) {
            return time.getMinute() % 30 == 0 && time.getSecond() == 0 && time.getNano() == 0;
        }
    }

    record Range(Instant serverTime, Instant from, Instant until) {
        Range(Instant now, LocalDateTime from, LocalDateTime until) {
            this(now, from.atZone(ZONE).toInstant(), until.atZone(ZONE).toInstant());
        }

        long ticks() {
            return Duration.between(from, until).toMinutes() / 30;
        }
    }

    record Station(String stationId, String name, String address, String locality, String city,
                   String pinCode, String supportPhone, String zone) {}
    record Quote(String chargerId, String label, String connector, String supply, BigDecimal maxKw,
                 long feePaise, long tariffPaisePerKwh, long chargerVersion) {}
    record Match(Station station, Quote charger, int eligibleTicks) {}
    record SearchResult(Range range, Mode mode, Sort sort, Page page, List<Match> matches) {}
    record Detail(Instant serverTime, Station station, Page page, List<Quote> chargers) {}
    record Slot(String intervalId, LocalDate date, int tick, Instant startsAt, String occupancy,
                boolean salesPaused, boolean serviceBlocked, boolean canHold) {}
    record Grid(Range range, Station station, Quote charger, List<Slot> intervals) {}

    private final DiscoveryRepository repository;

    DiscoveryService(DiscoveryRepository repository) {
        this.repository = repository;
    }

    SearchResult search(Dates dates, Filters filters, Mode mode, Sort sort, Page page) {
        Range range = dates.resolve(repository.now());
        int required = mode == Mode.FULL ? Math.toIntExact(range.ticks()) : 1;
        return new SearchResult(range, mode, sort, page, repository.search(range, filters, required, sort, page));
    }

    Detail detail(long station, Page page) {
        return repository.detail(repository.now(), station, page);
    }

    Grid grid(long station, long charger, Dates dates, Long interval) {
        Instant now = repository.now();
        LocalDateTime midnight = now.atZone(ZONE).toLocalDate().atStartOfDay();
        Range range = interval == null ? dates.resolve(now) : new Range(now, midnight, midnight.plusDays(7));
        return repository.grid(range, station, charger, interval);
    }
}
