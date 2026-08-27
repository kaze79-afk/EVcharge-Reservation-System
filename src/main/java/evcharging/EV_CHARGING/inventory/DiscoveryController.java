package evcharging.EV_CHARGING.inventory;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import static evcharging.EV_CHARGING.inventory.DiscoveryService.*;

@RestController
@RequestMapping("/api/stations")
class DiscoveryController {
    private final DiscoveryService discovery;

    DiscoveryController(DiscoveryService discovery) {
        this.discovery = discovery;
    }

    @GetMapping
    SearchResult search(@ModelAttribute Dates dates, @Valid @ModelAttribute Filters filters,
                        @RequestParam(defaultValue = "PARTIAL") Mode mode,
                        @RequestParam(defaultValue = "NAME") Sort sort,
                        @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return discovery.search(dates, filters, mode, sort, new Page(page, size));
    }

    @GetMapping("/{station}")
    Detail detail(@PathVariable long station, @RequestParam(defaultValue = "0") int page,
                  @RequestParam(defaultValue = "20") int size) {
        return discovery.detail(station, new Page(page, size));
    }

    @GetMapping("/{station}/chargers/{charger}/intervals")
    Grid intervals(@PathVariable long station, @PathVariable long charger, @ModelAttribute Dates dates) {
        return discovery.grid(station, charger, dates, null);
    }

    @GetMapping("/{station}/chargers/{charger}/intervals/{interval}")
    Grid interval(@PathVariable long station, @PathVariable long charger, @PathVariable long interval) {
        return discovery.grid(station, charger, null, interval);
    }
}
