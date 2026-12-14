package sumdu.edu.ua.travelapi.exception;

import lombok.Getter;

@Getter
public class OptimisticLockConflictException extends RuntimeException {

    private final Integer currentVersion;

    public OptimisticLockConflictException(Integer currentVersion) {
        super("Conflict: Travel plan was modified by another user");
        this.currentVersion = currentVersion;
    }
}
