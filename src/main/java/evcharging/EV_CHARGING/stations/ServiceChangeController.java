package evcharging.EV_CHARGING.stations;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.request.RequestIds;
import evcharging.EV_CHARGING.stations.ServiceChange.Confirmation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/owner/stations/{station}")
class ServiceChangeController {
    private final ServiceChangeService service;

    ServiceChangeController(ServiceChangeService service) {
        this.service = service;
    }

    @PostMapping("/changes/preview")
    ServiceChangeService.Preview preview(@AuthenticationPrincipal Actor owner, @PathVariable long station,
                                          @Valid @RequestBody ServiceChange change) {
        return service.preview(owner, station, change);
    }

    @PostMapping("/changes")
    ServiceChangeService.Receipt confirm(@AuthenticationPrincipal Actor owner, @PathVariable long station,
                                         @Valid @RequestBody Confirmation confirmation, HttpServletRequest request) {
        return service.confirm(owner, station, confirmation, RequestIds.from(request));
    }

    @PostMapping("/restrictions/{restriction}/lift")
    ServiceChangeRepository.Restriction lift(@AuthenticationPrincipal Actor owner, @PathVariable long station,
                                              @PathVariable long restriction, @Valid @RequestBody StationInputs.Activation body,
                                              HttpServletRequest request) {
        return service.lift(owner, station, restriction, body.version(), RequestIds.from(request));
    }

    @GetMapping("/service")
    ServiceChangeRepository.Dashboard dashboard(@AuthenticationPrincipal Actor owner, @PathVariable long station) {
        return service.dashboard(owner, station);
    }
}
