package sumdu.edu.ua.travelapi.exception;

import lombok.Getter;

@Getter
public class OptimisticLockConflictException extends RuntimeException {

    private final Integer currentVersion;

    public OptimisticLockConflictException(Integer currentVersion) {
        this("Travel plan", currentVersion);
    }

    public OptimisticLockConflictException(String resourceName, Integer currentVersion) {
        super("Conflict: " + resourceName + " was modified by another user");
        this.currentVersion = currentVersion;
    }
}
