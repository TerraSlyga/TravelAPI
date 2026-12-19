package sumdu.edu.ua.travelapi.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import sumdu.edu.ua.travelapi.dto.HealthCheckResponse;
import sumdu.edu.ua.travelapi.sharding.ShardRoutingDataSource;

import javax.sql.DataSource;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.Map;

@Slf4j
@RestController
public class HealthController {

    private static final String STATUS_HEALTHY = "healthy";
    private static final String STATUS_UNHEALTHY = "unhealthy";
    private static final int DB_QUERY_TIMEOUT_SECONDS = 2;

    private final DataSource dataSource;
    private final ShardRoutingDataSource shardRoutingDataSource;

    public HealthController(
            DataSource dataSource,
            ObjectProvider<ShardRoutingDataSource> shardRoutingDataSourceProvider
    ) {
        this.dataSource = dataSource;
        this.shardRoutingDataSource = shardRoutingDataSourceProvider.getIfAvailable();
    }

    @GetMapping("/health")
    public ResponseEntity<HealthCheckResponse> healthCheck() {
        long startNanos = System.nanoTime();
        boolean dbHealthy = checkDatabase();
        long responseTimeMs = (System.nanoTime() - startNanos) / 1_000_000L;

        String status = dbHealthy ? STATUS_HEALTHY : STATUS_UNHEALTHY;
        HealthCheckResponse response = HealthCheckResponse.builder()
                .status(status)
                .timestamp(Instant.now())
                .uptime(ManagementFactory.getRuntimeMXBean().getUptime())
                .database(HealthCheckResponse.DatabaseHealth.builder()
                        .status(status)
                        .responseTime(responseTimeMs)
                        .build())
                .build();

        return ResponseEntity
                .status(dbHealthy ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(response);
    }

    private boolean checkDatabase() {
        if (shardRoutingDataSource != null) {
            for (Map.Entry<String, DataSource> entry : shardRoutingDataSource.getShardPools().entrySet()) {
                if (!pingDataSource(entry.getValue(), "shard-" + entry.getKey())) {
                    return false;
                }
            }
            return true;
        }
        return pingDataSource(dataSource, "default");
    }

    private boolean pingDataSource(DataSource target, String label) {
        try (Connection connection = target.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT 1")) {
            statement.setQueryTimeout(DB_QUERY_TIMEOUT_SECONDS);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        } catch (Exception ex) {
            log.warn("Database health check failed on {}: {}", label, ex.getMessage());
            return false;
        }
    }
}
