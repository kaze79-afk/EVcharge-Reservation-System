package evcharging.EV_CHARGING.reporting;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.Year;
import java.time.YearMonth;
import java.util.Set;

import evcharging.EV_CHARGING.identity.Actor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import static evcharging.EV_CHARGING.request.ApiError.*;

@RestController
class ReportController {
    private final ReportService reports;

    ReportController(ReportService reports) {
        this.reports = reports;
    }

    @GetMapping("/api/owner/stations/{station}/report")
    ReportService.Report report(@AuthenticationPrincipal Actor actor, @PathVariable long station,
                                @RequestParam MultiValueMap<String, String> query) {
        return reports.read(actor, station, period(query));
    }

    private ReportService.Period period(MultiValueMap<String, String> query) {
        if (query.values().stream().anyMatch(values -> values.size() != 1)) throw new Failure(INVALID_REQUEST);
        try {
            if (query.keySet().equals(Set.of("month"))) {
                var start = YearMonth.parse(query.getFirst("month")).atDay(1);
                return new ReportService.Period(start, start.plusMonths(1));
            }
            if (query.keySet().equals(Set.of("year")) && query.getFirst("year").matches("[0-9]{4}")) {
                var start = Year.parse(query.getFirst("year")).atDay(1);
                return new ReportService.Period(start, start.plusYears(1));
            }
            if (query.keySet().equals(Set.of("from", "until"))) {
                return new ReportService.Period(LocalDate.parse(query.getFirst("from")),
                        LocalDate.parse(query.getFirst("until")));
            }
        } catch (DateTimeException invalid) {
            throw new Failure(INVALID_REQUEST);
        }
        throw new Failure(INVALID_REQUEST);
    }
}
