package sumdu.edu.ua.travelapi.sharding;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Configuration
@EnableConfigurationProperties(ShardingProperties.class)
@ConditionalOnProperty(prefix = "travelapi.sharding", name = "enabled", havingValue = "true")
public class ShardedDataSourceConfig {

    @Bean(destroyMethod = "close")
    public ShardRoutingDataSource shardRoutingDataSource(
            ShardingProperties properties,
            ObjectMapper objectMapper
    ) throws IOException {
        Map<String, ShardTarget> rawMapping = loadMapping(properties.mappingFile(), objectMapper);

        Map<String, ShardTarget> normalizedMapping = new LinkedHashMap<>(16);
        for (Map.Entry<String, ShardTarget> entry : rawMapping.entrySet()) {
            String key = ShardRoutingContext.normalizeShardKey(entry.getKey());
            normalizedMapping.put(key, entry.getValue());
        }

        for (String expectedKey : ShardRoutingContext.ALL_SHARD_KEYS) {
            if (!normalizedMapping.containsKey(expectedKey)) {
                throw new IllegalStateException(
                        "Missing shard key '" + expectedKey + "' in mapping file: " + properties.mappingFile()
                );
            }
        }

        Map<String, DataSource> shardPools = new LinkedHashMap<>(16);
        List<HikariDataSource> hikariPools = new ArrayList<>(16);

        try {
            for (String shardKey : ShardRoutingContext.ALL_SHARD_KEYS) {
                ShardTarget target = normalizedMapping.get(shardKey);
                String jdbcUrl = target.resolveJdbcUrl();

                HikariConfig config = new HikariConfig();
                config.setPoolName("travelapi-shard-" + shardKey);
                config.setJdbcUrl(jdbcUrl);
                config.setUsername(properties.username());
                config.setPassword(properties.password());
                config.setDriverClassName(properties.driverClassName());
                config.setMaximumPoolSize(properties.maximumPoolSize());
                config.setMinimumIdle(properties.minimumIdle());
                config.setConnectionTimeout(properties.connectionTimeout());

                log.info("Initializing shard pool '{}' -> {}", shardKey, jdbcUrl);
                HikariDataSource pool = new HikariDataSource(config);
                hikariPools.add(pool);
                shardPools.put(shardKey, pool);
            }
        } catch (RuntimeException ex) {
            for (HikariDataSource created : hikariPools) {
                try {
                    created.close();
                } catch (Exception ignored) {
                }
            }
            throw ex;
        }

        ShardRoutingDataSource routingDataSource = new ShardRoutingDataSource(shardPools, () -> {
            for (HikariDataSource pool : hikariPools) {
                try {
                    pool.close();
                } catch (Exception ex) {
                    log.warn("Failed to close shard pool {}: {}", pool.getPoolName(), ex.getMessage());
                }
            }
        });
        routingDataSource.afterPropertiesSet();
        return routingDataSource;
    }

    @Bean
    @Primary
    public DataSource dataSource(ShardRoutingDataSource shardRoutingDataSource) {
        return new LazyConnectionDataSourceProxy(shardRoutingDataSource);
    }

    private Map<String, ShardTarget> loadMapping(String mappingLocation, ObjectMapper objectMapper) throws IOException {
        TypeReference<Map<String, ShardTarget>> typeRef = new TypeReference<>() {
        };

        if (mappingLocation.startsWith("classpath:")) {
            String cpPath = mappingLocation.substring("classpath:".length());
            ClassPathResource resource = new ClassPathResource(cpPath);
            try (InputStream in = resource.getInputStream()) {
                return objectMapper.readValue(in, typeRef);
            }
        }

        Path filePath = Path.of(mappingLocation);
        if (Files.exists(filePath)) {
            try (InputStream in = Files.newInputStream(filePath)) {
                return objectMapper.readValue(in, typeRef);
            }
        }

        ClassPathResource fallback = new ClassPathResource(mappingLocation);
        if (fallback.exists()) {
            try (InputStream in = fallback.getInputStream()) {
                return objectMapper.readValue(in, typeRef);
            }
        }

        throw new IllegalStateException("Shard mapping file not found: " + mappingLocation);
    }
}
