package sumdu.edu.ua.travelapi.sharding;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.function.Supplier;

@Component
public class ShardExecutionRouter {

    private final boolean shardingEnabled;

    public ShardExecutionRouter(ObjectProvider<ShardRoutingDataSource> shardRoutingDataSourceProvider) {
        this.shardingEnabled = shardRoutingDataSourceProvider.getIfAvailable() != null;
    }

    public boolean isShardingEnabled() {
        return shardingEnabled;
    }

    public <T> T executeOnUuid(UUID entityOrPlanId, Supplier<T> action) {
        try (ShardRoutingContext.Scope ignored = ShardRoutingContext.openForUuid(entityOrPlanId)) {
            return action.get();
        }
    }

    public void runOnUuid(UUID entityOrPlanId, Runnable action) {
        try (ShardRoutingContext.Scope ignored = ShardRoutingContext.openForUuid(entityOrPlanId)) {
            action.run();
        }
    }

    public <T> T executeOnShard(String shardKey, Supplier<T> action) {
        try (ShardRoutingContext.Scope ignored = ShardRoutingContext.open(shardKey)) {
            return action.get();
        }
    }

    public <T> List<T> fanOutFlat(Function<String, Collection<T>> shardQuery) {
        if (!shardingEnabled) {
            return new ArrayList<>(shardQuery.apply(ShardRoutingContext.DEFAULT_SHARD_KEY));
        }

        List<T> aggregated = new ArrayList<>();
        for (String shardKey : ShardRoutingContext.ALL_SHARD_KEYS) {
            Collection<T> shardItems = executeOnShard(shardKey, () -> shardQuery.apply(shardKey));
            if (shardItems != null && !shardItems.isEmpty()) {
                aggregated.addAll(shardItems);
            }
        }
        return aggregated;
    }

    public <T> Optional<ShardMatch<T>> findFirstAcrossShards(
            String preferredShardKey,
            Function<String, Optional<T>> shardFinder
    ) {
        if (!shardingEnabled) {
            return shardFinder.apply(ShardRoutingContext.DEFAULT_SHARD_KEY)
                    .map(val -> new ShardMatch<>(ShardRoutingContext.DEFAULT_SHARD_KEY, val));
        }

        String normalizedPreferred = preferredShardKey != null
                ? ShardRoutingContext.normalizeShardKey(preferredShardKey)
                : null;

        if (normalizedPreferred != null) {
            Optional<T> direct = executeOnShard(normalizedPreferred, () -> shardFinder.apply(normalizedPreferred));
            if (direct.isPresent()) {
                return Optional.of(new ShardMatch<>(normalizedPreferred, direct.get()));
            }
        }

        for (String shardKey : ShardRoutingContext.ALL_SHARD_KEYS) {
            if (shardKey.equals(normalizedPreferred)) {
                continue;
            }
            Optional<T> found = executeOnShard(shardKey, () -> shardFinder.apply(shardKey));
            if (found.isPresent()) {
                return Optional.of(new ShardMatch<>(shardKey, found.get()));
            }
        }

        return Optional.empty();
    }

    public <T> T callOnShard(String shardKey, Callable<T> callable) throws Exception {
        try (ShardRoutingContext.Scope ignored = ShardRoutingContext.open(shardKey)) {
            return callable.call();
        }
    }

    public record ShardMatch<T>(String shardKey, T value) {
    }
}
