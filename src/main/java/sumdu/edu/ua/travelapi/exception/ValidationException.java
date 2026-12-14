package sumdu.edu.ua.travelapi.exception;

import lombok.Getter;

import java.util.List;

@Getter
public class ValidationException extends RuntimeException {

    private final List<String> details;

    public ValidationException(String detail) {
        super("Validation error");
        this.details = List.of(detail);
    }

    public ValidationException(List<String> details) {
        super("Validation error");
        this.details = List.copyOf(details);
    }
}
