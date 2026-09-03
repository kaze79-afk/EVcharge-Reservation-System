package evcharging.EV_CHARGING.payment;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.UUID;

import evcharging.EV_CHARGING.payment.mock.MockCallbacks;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
@Profile({"local", "test"})
@ConditionalOnProperty(name = "evcharge.payment.callbacks", matchIfMissing = true)
class PaymentCallbacks {
    private final MockCallbacks provider;
    private final PaymentResults results;
    private final JsonMapper json = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    PaymentCallbacks(MockCallbacks provider, PaymentResults results) {
        this.provider = provider;
        this.results = results;
    }

    @EventListener
    public void receive(MockCallbacks.SignedCallback message) throws NoSuchAlgorithmException {
        if (message.body() == null || message.body().length() > 8192) return;
        byte[] bytes = message.body().getBytes(UTF_8);
        if (!provider.authentic(bytes, message.signature())) return;

        PaymentResults.Receipt receipt;
        try {
            var root = json.readTree(bytes);
            if (root == null || root.size() != 5 || !"evcharge-mock".equals(text(root, "account"))) return;
            Instant sent = Instant.parse(text(root, "sentAt"));
            Instant now = Instant.now();
            if (sent.isBefore(now.minusSeconds(300)) || sent.isAfter(now.plusSeconds(30))) return;
            var data = root.path("data");
            String type = text(root, "type");
            Gateway.Evidence observation = "REFUND_SUCCEEDED".equals(type) ? refund(data) : payment(data);
            if (!type.equals(observation.eventType())) return;
            receipt = new PaymentResults.Receipt(uuid(root, "eventId"), sent, observation,
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (JacksonException | IllegalArgumentException | DateTimeParseException malformed) {
            return;
        }
        // Never swallow database or commit failures as malformed input.
        results.receive(receipt);
    }

    private Gateway.Payment payment(JsonNode data) {
        var charge = data.path("charge");
        if (data.size() != 4 || charge.size() != 4) throw new IllegalArgumentException();
        var status = Gateway.Status.valueOf(text(data, "status"));
        var terms = new Gateway.Charge(uuid(charge, "merchantRef"), number(charge, "orderId"),
                number(charge, "amountPaise"), currency(charge));
        return new Gateway.Payment(terms, uuid(data, "paymentId"), status, Instant.parse(text(data, "recordedAt")));
    }

    private Gateway.Refund refund(JsonNode data) {
        var request = data.path("request");
        if (data.size() != 3 || request.size() != 4) throw new IllegalArgumentException();
        var terms = new Gateway.ReturnRequest(uuid(request, "merchantRef"), uuid(request, "paymentId"),
                number(request, "amountPaise"), currency(request));
        return new Gateway.Refund(terms, uuid(data, "refundId"), Instant.parse(text(data, "recordedAt")));
    }

    private String currency(JsonNode object) {
        String code = text(object, "currency");
        if (!code.matches("[A-Z]{3}")) throw new IllegalArgumentException();
        return code;
    }

    private String text(JsonNode object, String field) {
        var value = object.path(field);
        if (!value.isString()) throw new IllegalArgumentException();
        return value.asString();
    }

    private long number(JsonNode object, String field) {
        var value = object.path(field);
        if (!value.isIntegralNumber()) throw new IllegalArgumentException();
        return Long.parseLong(value.asString());
    }

    private UUID uuid(JsonNode object, String field) {
        String raw = text(object, field);
        UUID id = UUID.fromString(raw);
        if (!id.toString().equals(raw)) throw new IllegalArgumentException();
        return id;
    }
}
