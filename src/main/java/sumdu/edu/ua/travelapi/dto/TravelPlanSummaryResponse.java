package sumdu.edu.ua.travelapi.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;
import sumdu.edu.ua.travelapi.entity.TravelPlan;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

@Builder
public record TravelPlanSummaryResponse(
        UUID id,
        String title,
        String description,
        @JsonProperty("start_date") LocalDate startDate,
        @JsonProperty("end_date") LocalDate endDate,
        BigDecimal budget,
        String currency,
        @JsonProperty("is_public") Boolean isPublic,
        Integer version,
        @JsonProperty("created_at") OffsetDateTime createdAt,
        @JsonProperty("updated_at") OffsetDateTime updatedAt,
        @JsonProperty("location_count") long locationCount
) {
    public static TravelPlanSummaryResponse from(TravelPlan plan, long locationCount) {
        return TravelPlanSummaryResponse.builder()
                .id(plan.getId())
                .title(plan.getTitle())
                .description(plan.getDescription())
                .startDate(plan.getStartDate())
                .endDate(plan.getEndDate())
                .budget(plan.getBudget())
                .currency(plan.getCurrency())
                .isPublic(plan.getIsPublic())
                .version(plan.getVersion())
                .createdAt(plan.getCreatedAt())
                .updatedAt(plan.getUpdatedAt())
                .locationCount(locationCount)
                .build();
    }
}
