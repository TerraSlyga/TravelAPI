package sumdu.edu.ua.travelapi.sharding;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "travelapi.sharding")
public record ShardingProperties(
        boolean enabled,
        String mappingFile,
        String username,
        String password,
        String driverClassName,
        Integer maximumPoolSize,
        Integer minimumIdle,
        Long connectionTimeout
) {
    public ShardingProperties {
        if (mappingFile == null || mappingFile.isBlank()) {
            mappingFile = "mapping.json";
        }
        if (driverClassName == null || driverClassName.isBlank()) {
            driverClassName = "org.postgresql.Driver";
        }
        if (maximumPoolSize == null || maximumPoolSize < 1) {
            maximumPoolSize = 10;
        }
        if (minimumIdle == null || minimumIdle < 0) {
            minimumIdle = Math.min(2, maximumPoolSize);
        }
        if (connectionTimeout == null || connectionTimeout < 250L) {
            connectionTimeout = 5000L;
        }
    }
}
