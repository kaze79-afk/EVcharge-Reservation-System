package evcharging.EV_CHARGING.stations;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.request.ReplaySafeCommands.Result;
import evcharging.EV_CHARGING.request.RequestIds;
import evcharging.EV_CHARGING.stations.StationInputs.Activation;
import evcharging.EV_CHARGING.stations.StationInputs.Site;
import evcharging.EV_CHARGING.stations.StationInputs.Unit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/owner/stations")
class StationController {
    private final StationService service;

    StationController(StationService service) {
        this.service = service;
    }

    @PostMapping("/{station}/activate")
    ResponseEntity<?> activateStation(@AuthenticationPrincipal Actor actor, @PathVariable long station,
                                      @Valid @RequestBody Activation body, HttpServletRequest request) {
        return response(service.activateStation(actor, RequestIds.from(request), station, body.version()));
    }

    @PostMapping("/{station}/chargers/{charger}/activate")
    ResponseEntity<?> activateCharger(@AuthenticationPrincipal Actor actor, @PathVariable long station,
                                      @PathVariable long charger, @Valid @RequestBody Activation body,
                                      HttpServletRequest request) {
        return response(service.activateCharger(actor, RequestIds.from(request), station, charger, body.version()));
    }

    @GetMapping("/{station}")
    StationService.Station station(@AuthenticationPrincipal Actor actor, @PathVariable long station) {
        return service.station(actor, station);
    }

    @GetMapping("/{station}/chargers/{charger}")
    StationService.Charger charger(@AuthenticationPrincipal Actor actor, @PathVariable long station,
                                   @PathVariable long charger) {
        return service.charger(actor, station, charger);
    }

    @PostMapping
    ResponseEntity<?> createStation(@AuthenticationPrincipal Actor actor, @Valid @RequestBody Site body,
                                    HttpServletRequest request) {
        return response(service.saveStation(actor, RequestIds.from(request), null, body));
    }

    @PutMapping("/{station}")
    ResponseEntity<?> editStation(@AuthenticationPrincipal Actor actor, @PathVariable long station,
                                  @Valid @RequestBody Site body, HttpServletRequest request) {
        return response(service.saveStation(actor, RequestIds.from(request), station, body));
    }

    @PostMapping("/{station}/chargers")
    ResponseEntity<?> createCharger(@AuthenticationPrincipal Actor actor, @PathVariable long station,
                                    @Valid @RequestBody Unit body, HttpServletRequest request) {
        return response(service.saveCharger(actor, RequestIds.from(request), station, null, body));
    }

    @PutMapping("/{station}/chargers/{charger}")
    ResponseEntity<?> editCharger(@AuthenticationPrincipal Actor actor, @PathVariable long station,
                                  @PathVariable long charger, @Valid @RequestBody Unit body, HttpServletRequest request) {
        return response(service.saveCharger(actor, RequestIds.from(request), station, charger, body));
    }

    private ResponseEntity<?> response(Result<?> result) {
        return ResponseEntity.status(result.status()).body(result.body());
    }
}
