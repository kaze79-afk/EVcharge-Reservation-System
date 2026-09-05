package evcharging.EV_CHARGING.stations;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;

import evcharging.EV_CHARGING.request.WholeNumber;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import static evcharging.EV_CHARGING.request.ApiError.*;

record ServiceChange(@NotNull Action action, @Pattern(regexp = "[1-9][0-9]{0,18}") String chargerId,
                     @NotNull @PositiveOrZero @JsonDeserialize(using = WholeNumber.class) Long version,
                     @NotBlank @Size(max = 500) String reason, String fromAt, String untilAt,
                     @Size(max = 100) String connector, @Pattern(regexp = "AC|DC") String supply,
                     @Positive @Digits(integer = 6, fraction = 2) BigDecimal maxKw,
                     @Size(max = 48) @JsonDeserialize(contentUsing = WholeNumber.class)
                     List<@NotNull @Min(0) @Max(47) Long> ticks) {
    enum Action {
        PAUSE_SALES, MAINTENANCE, OUTAGE, EQUIPMENT, HOURS, RETIRE_HONOR, RETIRE_CLOSE, FINALIZE;

        boolean hard() {
            return this == MAINTENANCE || this == OUTAGE || this == EQUIPMENT || this == RETIRE_CLOSE;
        }
    }

    record Confirmation(@NotNull @Valid ServiceChange change,
                        @NotNull @Pattern(regexp = "[0-9a-f]{128}") String previewToken,
                        @NotNull @JsonDeserialize(using = ExplicitBoolean.class) Boolean emergency) {}

    // Emergency approval must be explicit. Do not coerce strings or numbers into consent.
    static final class ExplicitBoolean extends ValueDeserializer<Boolean> {
        @Override
        public Boolean deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_TRUE)) return true;
            if (parser.hasToken(JsonToken.VALUE_FALSE)) return false;
            return context.reportInputMismatch(Boolean.class, "Expected a boolean");
        }
    }

    ServiceChange {
        if (chargerId != null) Long.parseLong(chargerId);
        if (ticks != null && ticks.stream().noneMatch(java.util.Objects::isNull)) {
            if (ticks.stream().distinct().count() != ticks.size()) throw new IllegalArgumentException();
            ticks = ticks.stream().sorted().toList();
        }
        if (maxKw != null && maxKw.scale() <= 2 && maxKw.scale() >= -6) maxKw = maxKw.setScale(2);
        if (fromAt != null) fromAt = instant(fromAt).toString();
        if (untilAt != null) untilAt = instant(untilAt).toString();
    }

    private static Instant instant(String value) {
        try {
            Instant time = OffsetDateTime.parse(value).toInstant();
            if (time.getNano() % 1000 != 0 || time.isBefore(Instant.EPOCH)
                    || time.isAfter(Instant.parse("9999-12-31T23:59:59Z"))) throw new IllegalArgumentException();
            return time;
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    Long unit() {
        return chargerId == null ? null : Long.valueOf(chargerId);
    }

    void validate(boolean emergency) {
        boolean range = switch (action) {
            case PAUSE_SALES, MAINTENANCE, OUTAGE -> true;
            default -> false;
        };
        if (range != (fromAt != null) || untilAt != null && (!range ||
                !Instant.parse(untilAt).isAfter(Instant.parse(fromAt)))) throw new Failure(INVALID_REQUEST);
        if (action == Action.EQUIPMENT) {
            if (chargerId == null || connector == null || connector.isBlank() || supply == null || maxKw == null)
                throw new Failure(INVALID_REQUEST);
        } else if (connector != null || supply != null || maxKw != null) throw new Failure(INVALID_REQUEST);
        if ((action == Action.HOURS) != (ticks != null) || ticks != null && chargerId == null
                || emergency && !action.hard()) throw new Failure(INVALID_REQUEST);
    }
}
