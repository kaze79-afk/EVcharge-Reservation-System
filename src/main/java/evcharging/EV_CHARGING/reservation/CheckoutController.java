package evcharging.EV_CHARGING.reservation;

import java.util.List;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.request.ApiError;
import evcharging.EV_CHARGING.request.CommandInput;
import evcharging.EV_CHARGING.request.RequestIds;
import evcharging.EV_CHARGING.request.WholeNumber;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.annotation.JsonDeserialize;

@RestController
@RequestMapping("/api/checkouts")
class CheckoutController {
    private final CheckoutService service;

    CheckoutController(CheckoutService service) {
        this.service = service;
    }

    record Selection(@NotNull String chargerId, @NotEmpty @Size(max = 336) List<@NotNull String> intervalIds,
                     @NotNull @PositiveOrZero @JsonDeserialize(using = WholeNumber.class)
                     Long acceptedChargerVersion) {}

    private long id(String value) {
        if (!value.matches("[1-9][0-9]{0,18}")) throw new ApiError.Failure(ApiError.INVALID_REQUEST);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException overflow) {
            throw new ApiError.Failure(ApiError.INVALID_REQUEST);
        }
    }

    @PostMapping
    ResponseEntity<Checkout> hold(@AuthenticationPrincipal Actor actor, @Valid @RequestBody Selection selection,
                                  HttpServletRequest request) {
        var slots = CommandInput.distinctSortedIds(selection.intervalIds().stream().map(this::id).toList());
        var result = service.hold(actor, RequestIds.from(request), id(selection.chargerId()), slots,
                selection.acceptedChargerVersion());
        return ResponseEntity.status(result.status()).body(result.body());
    }

    @GetMapping("/{reservation}")
    Checkout read(@AuthenticationPrincipal Actor actor, @PathVariable String reservation) {
        return service.read(actor, id(reservation));
    }

    @PostMapping("/{reservation}/withdraw")
    Checkout withdraw(@AuthenticationPrincipal Actor actor, @PathVariable String reservation,
                      @RequestBody(required = false) byte[] body, HttpServletRequest request) {
        if (body != null && body.length > 0) throw new ApiError.Failure(ApiError.INVALID_REQUEST);
        return service.withdraw(actor, RequestIds.from(request), id(reservation));
    }
}
