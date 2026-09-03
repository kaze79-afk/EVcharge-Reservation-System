package evcharging.EV_CHARGING.payment;

import evcharging.EV_CHARGING.identity.Actor;
import evcharging.EV_CHARGING.request.ApiError;
import evcharging.EV_CHARGING.request.RequestIds;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile({"local", "test"})
@RequestMapping("/api")
class PurchaseController {
    private final PaymentService payments;
    private final DriverOrders orders;

    PurchaseController(PaymentService payments, DriverOrders orders) {
        this.payments = payments;
        this.orders = orders;
    }

    @PostMapping("/checkouts/{reservation}/pay")
    DriverOrder pay(@AuthenticationPrincipal Actor actor, @PathVariable String reservation,
                    @RequestBody(required = false) byte[] body, HttpServletRequest request) {
        var order = payments.pay(actor, command(request, body), id(reservation));
        return orders.detail(actor, order.id());
    }

    @GetMapping("/orders")
    DriverOrder.History history(@AuthenticationPrincipal Actor actor, @RequestParam(required = false) String before) {
        return orders.history(actor, before == null ? 0 : id(before));
    }

    @GetMapping("/orders/{order}")
    DriverOrder detail(@AuthenticationPrincipal Actor actor, @PathVariable String order) {
        return orders.detail(actor, id(order));
    }

    @PostMapping("/orders/{order}/cancel-remaining")
    DriverOrder cancel(@AuthenticationPrincipal Actor actor, @PathVariable String order,
                       @RequestBody(required = false) byte[] body, HttpServletRequest request) {
        return orders.cancel(actor, id(order), command(request, body));
    }

    private RequestIds command(HttpServletRequest request, byte[] body) {
        if (request.getQueryString() != null || (body != null && body.length > 0)) {
            throw new ApiError.Failure(ApiError.INVALID_REQUEST);
        }
        return RequestIds.from(request);
    }

    private long id(String value) {
        if (!value.matches("[1-9][0-9]{0,18}")) throw new ApiError.Failure(ApiError.INVALID_REQUEST);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException overflow) {
            throw new ApiError.Failure(ApiError.INVALID_REQUEST);
        }
    }
}
