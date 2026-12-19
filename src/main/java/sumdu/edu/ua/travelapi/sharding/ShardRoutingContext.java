package sumdu.edu.ua.travelapi.sharding;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

public final class ShardRoutingContext {

    public static final List<String> ALL_SHARD_KEYS = List.of(
            "0", "1", "2", "3",
            "4", "5", "6", "7",
            "8", "9", "a", "b",
            "c", "d", "e", "f"
    );

    public static final String DEFAULT_SHARD_KEY = "0";

    private static final ThreadLocal<String> CURRENT_SHARD = new ThreadLocal<>();

    private ShardRoutingContext() {
    }

    public static String shardKeyForUuid(UUID id) {
        Objects.requireNonNull(id, "UUID must not be null for shard routing");
        // Lower 4 bits of leastSignificantBits correspond directly to the last hex character (0..f)
        int lastNibble = (int) (id.getLeastSignificantBits() & 0xFL);
        return ALL_SHARD_KEYS.get(lastNibble);
    }

    public static String shardKeyForString(String rawUuid) {
        if (rawUuid == null || rawUuid.isBlank()) {
            throw new IllegalArgumentException("UUID string must not be blank for shard routing");
        }
        char lastChar = Character.toLowerCase(rawUuid.charAt(rawUuid.length() - 1));
        int digit = Character.digit(lastChar, 16);
        if (digit < 0) {
            throw new IllegalArgumentException("Invalid hexadecimal shard suffix: " + lastChar);
        }
        return ALL_SHARD_KEYS.get(digit);
    }

    public static UUID generateUuidWithShardSuffix(String shardKey) {
        String normalized = normalizeShardKey(shardKey);
        long targetNibble = Character.digit(normalized.charAt(0), 16) & 0xFL;
        UUID base = UUID.randomUUID();
        long lsb = (base.getLeastSignificantBits() & ~0xFL) | targetNibble;
        return new UUID(base.getMostSignificantBits(), lsb);
    }

    public static String normalizeShardKey(String shardKey) {
        if (shardKey == null || shardKey.length() != 1) {
            throw new IllegalArgumentException("Shard key must be a single hex character 0..f: " + shardKey);
        }
        String lower = shardKey.toLowerCase(Locale.ROOT);
        if (Character.digit(lower.charAt(0), 16) < 0) {
            throw new IllegalArgumentException("Shard key must be a single hex character 0..f: " + shardKey);
        }
        return lower;
    }

    public static String getCurrentShard() {
        return CURRENT_SHARD.get();
    }

    public static Scope openForUuid(UUID id) {
        return open(shardKeyForUuid(id));
    }

    public static Scope open(String shardKey) {
        String normalized = normalizeShardKey(shardKey);
        String previous = CURRENT_SHARD.get();
        CURRENT_SHARD.set(normalized);
        return () -> {
            if (previous == null) {
                CURRENT_SHARD.remove();
            } else {
                CURRENT_SHARD.set(previous);
            }
        };
    }

    public static void clear() {
        CURRENT_SHARD.remove();
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
