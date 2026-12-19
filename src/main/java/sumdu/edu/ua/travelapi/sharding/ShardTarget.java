package sumdu.edu.ua.travelapi.sharding;

public record ShardTarget(
        String service,
        String host,
        Integer port,
        String database,
        String url
) {
    public String resolveJdbcUrl() {
        if (url != null && !url.isBlank()) {
            return url;
        }
        String resolvedHost = (host != null && !host.isBlank()) ? host : service;
        if (resolvedHost == null || resolvedHost.isBlank()) {
            throw new IllegalArgumentException("Shard mapping entry must specify 'host', 'service', or 'url'");
        }
        if (database == null || database.isBlank()) {
            throw new IllegalArgumentException("Shard mapping entry must specify 'database' or 'url'");
        }
        int resolvedPort = (port != null && port > 0) ? port : 5432;
        return "jdbc:postgresql://" + resolvedHost + ":" + resolvedPort + "/" + database;
    }
}
