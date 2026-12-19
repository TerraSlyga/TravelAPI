package sumdu.edu.ua.travelapi.sharding;

import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

import javax.sql.DataSource;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public class ShardRoutingDataSource extends AbstractRoutingDataSource implements AutoCloseable {

    private final Map<String, DataSource> shardPools;
    private final Runnable closeCallback;

    public ShardRoutingDataSource(Map<String, DataSource> shardPools, Runnable closeCallback) {
        this.shardPools = Collections.unmodifiableMap(new LinkedHashMap<>(shardPools));
        this.closeCallback = closeCallback;

        Map<Object, Object> targets = new LinkedHashMap<>(shardPools.size());
        targets.putAll(shardPools);
        setTargetDataSources(targets);
        DataSource defaultTarget = shardPools.get(ShardRoutingContext.DEFAULT_SHARD_KEY);
        if (defaultTarget != null) {
            setDefaultTargetDataSource(defaultTarget);
        }
    }

    @Override
    protected Object determineCurrentLookupKey() {
        String shard = ShardRoutingContext.getCurrentShard();
        return shard != null ? shard : ShardRoutingContext.DEFAULT_SHARD_KEY;
    }

    public Map<String, DataSource> getShardPools() {
        return shardPools;
    }

    @Override
    public void close() {
        if (closeCallback != null) {
            closeCallback.run();
        }
    }
}
