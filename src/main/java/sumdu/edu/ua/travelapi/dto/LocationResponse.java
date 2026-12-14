package sumdu.edu.ua.travelapi.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;
import sumdu.edu.ua.travelapi.entity.Location;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

@Builder
public record LocationResponse(
        UUID id,
        @JsonProperty("travel_plan_id") UUID travelPlanId,
        String name,
        String address,
        BigDecimal latitude,
        BigDecimal longitude,
        @JsonProperty("visit_order") Integer visitOrder,
        @JsonProperty("arrival_date") OffsetDateTime arrivalDate,
        @JsonProperty("departure_date") OffsetDateTime departureDate,
        BigDecimal budget,
        String notes,
        Integer version,
        @JsonProperty("created_at") OffsetDateTime createdAt
) {
    public static LocationResponse from(Location location) {
        return LocationResponse.builder()
                .id(location.getId())
                .travelPlanId(location.getTravelPlan().getId())
                .name(location.getName())
                .address(location.getAddress())
                .latitude(location.getLatitude())
                .longitude(location.getLongitude())
                .visitOrder(location.getVisitOrder())
                .arrivalDate(location.getArrivalDate())
                .departureDate(location.getDepartureDate())
                .budget(location.getBudget())
                .notes(location.getNotes())
                .version(location.getVersion())
                .createdAt(location.getCreatedAt())
                .build();
    }
}
