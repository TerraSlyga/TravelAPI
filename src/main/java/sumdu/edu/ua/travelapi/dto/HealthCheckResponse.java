package sumdu.edu.ua.travelapi.dto;

import lombok.Builder;

import java.time.Instant;

@Builder
public record HealthCheckResponse(
        String status,
        Instant timestamp,
        long uptime,
        DatabaseHealth database
) {
    @Builder
    public record DatabaseHealth(
            String status,
            long responseTime
    ) {
    }
}
