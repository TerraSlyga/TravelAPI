package sumdu.edu.ua.travelapi.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;

@Builder
public record ConflictResponse(
        String error,
        @JsonProperty("current_version") Integer currentVersion,
        String message
) {
}
