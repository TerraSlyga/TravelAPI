package sumdu.edu.ua.travelapi.sharding;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public record ShardTarget(
        String service,
        String host,
        Integer port,
        Integer localPort,
        String database,
        String url
) {
    private static final ConcurrentMap<String, Boolean> HOST_RESOLVABLE_CACHE = new ConcurrentHashMap<>();

    public String resolveJdbcUrl() {
        if (url != null && !url.isBlank()) {
            return url;
        }
        String configuredHost = (host != null && !host.isBlank()) ? host : service;
        if (configuredHost == null || configuredHost.isBlank()) {
            throw new IllegalArgumentException("Shard mapping entry must specify 'host', 'service', or 'url'");
        }
        if (database == null || database.isBlank()) {
            throw new IllegalArgumentException("Shard mapping entry must specify 'database' or 'url'");
        }

        int configuredPort = (port != null && port > 0) ? port : 5432;
        String effectiveHost = configuredHost;
        int effectivePort = configuredPort;

        if (!isResolvable(configuredHost)) {
            effectiveHost = "127.0.0.1";
            effectivePort = resolveFallbackLocalPort(configuredHost, configuredPort);
        }

        return "jdbc:postgresql://" + effectiveHost + ":" + effectivePort + "/" + database;
    }

    private int resolveFallbackLocalPort(String configuredHost, int defaultPort) {
        if (localPort != null && localPort > 0) {
            return localPort;
        }
        String svc = (service != null && !service.isBlank()) ? service : configuredHost;
        return switch (svc) {
            case "postgres_00" -> 5432;
            case "postgres_01" -> 5433;
            case "postgres_02" -> 5434;
            case "postgres_03" -> 5435;
            default -> defaultPort;
        };
    }

    private static boolean isResolvable(String hostname) {
        if ("localhost".equalsIgnoreCase(hostname) || "127.0.0.1".equals(hostname)) {
            return true;
        }
        return HOST_RESOLVABLE_CACHE.computeIfAbsent(hostname, h -> {
            try {
                InetAddress.getByName(h);
                return true;
            } catch (UnknownHostException ex) {
                return false;
            }
        });
    }
}
