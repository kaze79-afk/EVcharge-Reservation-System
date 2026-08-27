package evcharging.EV_CHARGING.stations;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.validation.constraints.*;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

final class StationInputs {
    private StationInputs() {}

    // Reject fractions before Jackson can truncate a price, tick or edit version.
    static class WholeNumber extends ValueDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(Long.class, "Expected an integer");
            }
            return parser.getLongValue();
        }
    }

    record Activation(@NotNull @PositiveOrZero @JsonDeserialize(using = WholeNumber.class) Long version) {}

    record Site(@NotBlank String name, @NotBlank String address, @NotBlank String locality,
                @NotBlank String city, @NotNull @Pattern(regexp = "[1-9][0-9]{5}") String pinCode,
                @NotNull @Pattern(regexp = "[+]?[0-9]{7,15}") String supportPhone,
                @PositiveOrZero @JsonDeserialize(using = WholeNumber.class) Long version) {
        Map<String, Object> fields() {
            return Map.of("name", name, "address", address, "locality", locality, "city", city,
                    "pinCode", pinCode, "supportPhone", supportPhone);
        }
    }

    record Unit(@NotBlank @Pattern(regexp = "[A-Z0-9._-]+") String physicalCode,
                @NotBlank String label, @NotBlank String connector,
                @NotNull @Pattern(regexp = "AC|DC") String supply,
                @NotNull @Positive @Digits(integer = 6, fraction = 2) BigDecimal maxKw,
                @NotNull @Positive @JsonDeserialize(using = WholeNumber.class) Long feePaise,
                @NotNull @PositiveOrZero @JsonDeserialize(using = WholeNumber.class) Long tariffPaisePerKwh,
                @NotNull @Size(max = 48) @JsonDeserialize(contentUsing = WholeNumber.class)
                List<@NotNull @Min(0) @Max(47) Long> ticks,
                @PositiveOrZero @JsonDeserialize(using = WholeNumber.class) Long version) {
        Unit {
            if (physicalCode != null) physicalCode = physicalCode.strip().toUpperCase(Locale.ROOT);
            if (ticks != null && !ticks.contains(null)) {
                if (ticks.stream().distinct().count() != ticks.size()) {
                    throw new IllegalArgumentException("Duplicate daily tick");
                }
                ticks = ticks.stream().sorted().toList();
            }
        }

        Map<String, Object> fields() {
            return Map.of("physicalCode", physicalCode, "label", label, "connector", connector, "supply", supply,
                    "maxKw", maxKw.stripTrailingZeros().toPlainString(), "feePaise", feePaise,
                    "tariffPaisePerKwh", tariffPaisePerKwh, "ticks", ticks);
        }
    }
}
