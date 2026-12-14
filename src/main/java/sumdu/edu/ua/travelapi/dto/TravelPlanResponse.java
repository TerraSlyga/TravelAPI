package sumdu.edu.ua.travelapi.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;
import sumdu.edu.ua.travelapi.entity.TravelPlan;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

@Builder
public record TravelPlanResponse(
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
        @JsonProperty("updated_at") OffsetDateTime updatedAt
) {
    public static TravelPlanResponse from(TravelPlan plan) {
        return TravelPlanResponse.builder()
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
                .build();
    }
}
