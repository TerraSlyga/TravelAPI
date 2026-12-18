package sumdu.edu.ua.travelapi.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Configuration properties for TravelAPI's bounded in-memory LRU read cache.
 * Sized around the expected active concurrent user count (up to 1200-2000 VUs in stress/spike tests).
 */
@ConfigurationProperties(prefix = "travelapi.cache")
public record TravelPlanCacheProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("1200") int activeUsers,
        @DefaultValue("2") int plansPerActiveUser,
        @DefaultValue("64") int listPagesCapacity,
        @DefaultValue("5m") Duration ttl
) {
    private static final int DEFAULT_ACTIVE_USERS = 1200;
    private static final int DEFAULT_PLANS_PER_USER = 2;
    private static final int DEFAULT_LIST_PAGES_CAPACITY = 64;
    private static final Duration DEFAULT_TTL = Duration.ofMinutes(5);

    public TravelPlanCacheProperties {
        if (activeUsers <= 0) {
            activeUsers = DEFAULT_ACTIVE_USERS;
        }
        if (plansPerActiveUser <= 0) {
            plansPerActiveUser = DEFAULT_PLANS_PER_USER;
        }
        if (listPagesCapacity <= 0) {
            listPagesCapacity = DEFAULT_LIST_PAGES_CAPACITY;
        }
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            ttl = DEFAULT_TTL;
        }
    }

    public static TravelPlanCacheProperties defaults() {
        return new TravelPlanCacheProperties(
                true,
                DEFAULT_ACTIVE_USERS,
                DEFAULT_PLANS_PER_USER,
                DEFAULT_LIST_PAGES_CAPACITY,
                DEFAULT_TTL
        );
    }

    public int maxDetailEntries() {
        return Math.max(64, activeUsers * plansPerActiveUser);
    }
}
