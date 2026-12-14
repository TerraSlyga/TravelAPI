package sumdu.edu.ua.travelapi.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

public record UpdateLocationRequest(
        @Size(min = 1, max = 200) String name,
        String address,
        @DecimalMin("-90.000000") @DecimalMax("90.000000") @Digits(integer = 4, fraction = 6) BigDecimal latitude,
        @DecimalMin("-180.000000") @DecimalMax("180.000000") @Digits(integer = 5, fraction = 6) BigDecimal longitude,
        @JsonProperty("arrival_date") OffsetDateTime arrivalDate,
        @JsonProperty("departure_date") OffsetDateTime departureDate,
        @DecimalMin("0.00") @Digits(integer = 8, fraction = 2) BigDecimal budget,
        String notes,
        @NotNull(message = "Version is required")
        @Min(value = 1, message = "Version must be at least 1")
        Integer version
) {
    @AssertTrue(message = "departure_date must not precede arrival_date")
    public boolean isChronological() {
        return arrivalDate == null || departureDate == null || !departureDate.isBefore(arrivalDate);
    }
}
