package evcharging.EV_CHARGING.payment.mock;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;

public class MockCallbacks {
    public record SignedCallback(String body, String signature) {}
    private record Event(UUID eventId, String account, Instant sentAt, String type, Object data) {}

    private final JsonMapper json;
    private final ApplicationEventPublisher events;
    private final SecretKeySpec key;

    public MockCallbacks(JsonMapper json, ApplicationEventPublisher events, byte[] secret) {
        this.json = json;
        this.events = events;
        this.key = new SecretKeySpec(secret, "HmacSHA256");
    }

    void publish(String type, Object evidence) {
        var event = new Event(UUID.randomUUID(), "evcharge-mock", Instant.now(), type, evidence);
        String body = json.writeValueAsString(event);
        events.publishEvent(new SignedCallback(body, HexFormat.of().formatHex(signature(body.getBytes(UTF_8)))));
    }

    public boolean authentic(byte[] body, String supplied) {
        return supplied != null && supplied.matches("[0-9a-f]{64}")
                && MessageDigest.isEqual(signature(body), HexFormat.of().parseHex(supplied));
    }

    private byte[] signature(byte[] body) {
        try {
            Mac mac = Mac.getInstance(key.getAlgorithm());
            mac.init(key);
            return mac.doFinal(body);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Mock signing unavailable", failure);
        }
    }
}
