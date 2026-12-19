package sumdu.edu.ua.travelapi.sharding.cli;

import sumdu.edu.ua.travelapi.sharding.ShardRoutingContext;
import sumdu.edu.ua.travelapi.sharding.ShardTarget;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * CLI tool that reads SQL directly from user input (interactive console prompt, piped stdin,
 * or inline CLI query argument), opens a dedicated JDBC connection and transaction to all 16
 * databases defined in {@code mapping.json}, executes the entire SQL script on each database,
 * and commits across all 16 databases ONLY if every single database succeeded without error;
 * otherwise rolls back all 16 open transactions.
 */
public final class ShardSqlMigrationCli {

    private static final String DEFAULT_MAPPING_FILE = "mapping.json";
    private static final String DEFAULT_ENV_FILE = ".env";

    private ShardSqlMigrationCli() {
    }

    public static void main(String[] args) {
        int exitCode = run(args, System.in, System.out, System.err);
        System.exit(exitCode);
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, System.in, out, err);
    }

    public static int run(String[] args, InputStream in, PrintStream out, PrintStream err) {
        CliOptions options;
        try {
            options = parseArgs(args);
        } catch (IllegalArgumentException ex) {
            err.println("ERROR: " + ex.getMessage());
            printUsage(err);
            return 2;
        }

        if (options.help()) {
            printUsage(out);
            return 0;
        }

        try {
            String sqlScript = resolveSqlScript(options, in, out);
            executeSqlAtomically(
                    sqlScript,
                    options.mappingFile(),
                    options.username(),
                    options.password(),
                    out,
                    err
            );
            return 0;
        } catch (IllegalArgumentException ex) {
            err.println("ERROR: " + ex.getMessage());
            return 2;
        } catch (Exception ex) {
            err.println("FAILED: " + ex.getMessage());
            return 1;
        }
    }

    private static String resolveSqlScript(CliOptions options, InputStream in, PrintStream out) throws IOException {
        if (options.inlineSql() != null && !options.inlineSql().isBlank()) {
            return stripBom(options.inlineSql());
        }

        if (in == null) {
            throw new IllegalArgumentException("No SQL provided via arguments or standard input.");
        }

        boolean interactiveTerminal = System.console() != null && in == System.in;
        if (interactiveTerminal) {
            out.println("Enter SQL script to execute across all 16 shards.");
            out.println("Finish input with '\\go' (or 'GO') on a new line, or press Ctrl+Z + Enter (Windows) / Ctrl+D (Unix):");
        }

        StringBuilder buffer = new StringBuilder();
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if ("\\go".equalsIgnoreCase(trimmed)
                    || ":go".equalsIgnoreCase(trimmed)
                    || "GO".equals(trimmed.toUpperCase(Locale.ROOT))) {
                break;
            }
            buffer.append(line).append('\n');
        }

        String sql = stripBom(buffer.toString());
        if (sql.isBlank()) {
            throw new IllegalArgumentException("SQL input is empty.");
        }
        return sql;
    }

    public static void executeSqlAtomically(
            String sqlScript,
            Path mappingFile,
            String username,
            String password,
            PrintStream out,
            PrintStream err
    ) throws IOException, SQLException {
        Objects.requireNonNull(mappingFile, "Mapping file path is required");
        if (!Files.isRegularFile(mappingFile)) {
            throw new IllegalArgumentException("Mapping file does not exist or is not a regular file: " + mappingFile);
        }

        String cleanedSql = stripBom(sqlScript);
        if (cleanedSql == null || cleanedSql.isBlank()) {
            throw new IllegalArgumentException("SQL input is empty.");
        }

        Map<String, ShardTarget> targets = loadValidatedSixteenTargets(mappingFile);
        List<ShardSession> sessions = new ArrayList<>(ShardRoutingContext.ALL_SHARD_KEYS.size());

        boolean committedAll = false;
        SQLException primaryFailure = null;
        RuntimeException unexpectedFailure = null;

        try {
            out.printf(
                    "Opening connections and transactions to all %d shard databases from '%s'...%n",
                    targets.size(),
                    mappingFile
            );

            // Phase 1: Open all 16 connections with autoCommit=false (explicit transaction on every shard)
            for (Map.Entry<String, ShardTarget> entry : targets.entrySet()) {
                String shardKey = entry.getKey();
                ShardTarget target = entry.getValue();
                String jdbcUrl = target.resolveJdbcUrl();

                Connection conn = openConnection(jdbcUrl, username, password);
                conn.setAutoCommit(false);
                sessions.add(new ShardSession(shardKey, target.database(), jdbcUrl, conn));
            }

            out.printf("Executing user SQL script across all %d shards...%n", sessions.size());

            // Phase 2: Execute the entire SQL script inside each shard's open transaction
            for (ShardSession session : sessions) {
                String label = formatShardLabel(session);
                try (Statement stmt = session.connection().createStatement()) {
                    stmt.execute(cleanedSql);
                    out.printf("  [OK] Executed on %s%n", label);
                } catch (SQLException ex) {
                    err.printf("  [ERROR] Execution failed on %s: %s%n", label, ex.getMessage());
                    throw new SQLException("SQL execution failed on " + label + ": " + ex.getMessage(), ex);
                }
            }

            // Phase 3: Verify all connections remain open and valid before committing
            for (ShardSession session : sessions) {
                if (session.connection().isClosed() || !session.connection().isValid(5)) {
                    throw new SQLException(
                            "Connection became invalid before commit on " + formatShardLabel(session)
                    );
                }
            }

            // Phase 4: All 16 databases succeeded without errors -> commit all 16 transactions
            out.printf("All %d shards executed cleanly. Committing transactions...%n", sessions.size());
            int committedCount = 0;
            for (ShardSession session : sessions) {
                try {
                    session.connection().commit();
                    committedCount++;
                } catch (SQLException commitEx) {
                    err.printf(
                            "  [CRITICAL] Commit failed on %s after %d/%d shards committed: %s%n",
                            formatShardLabel(session),
                            committedCount,
                            sessions.size(),
                            commitEx.getMessage()
                    );
                    rollbackRemaining(sessions, committedCount, err, commitEx);
                    committedAll = true;
                    throw commitEx;
                }
            }

            committedAll = true;
            out.printf("SUCCESS: Committed SQL script across all %d shard databases.%n", sessions.size());
        } catch (SQLException ex) {
            primaryFailure = ex;
        } catch (RuntimeException ex) {
            unexpectedFailure = ex;
        } finally {
            if (!committedAll && !sessions.isEmpty()) {
                err.printf("Rolling back transactions across %d open shard connection(s)...%n", sessions.size());
                Throwable holder = primaryFailure != null ? primaryFailure : unexpectedFailure;
                rollbackRemaining(sessions, 0, err, holder);
            }

            for (ShardSession session : sessions) {
                try {
                    session.connection().close();
                } catch (SQLException closeEx) {
                    err.printf("  [WARN] Failed to close connection for %s: %s%n",
                            formatShardLabel(session), closeEx.getMessage());
                }
            }
        }

        if (primaryFailure != null) {
            throw primaryFailure;
        }
        if (unexpectedFailure != null) {
            throw unexpectedFailure;
        }
    }

    private static void rollbackRemaining(
            List<ShardSession> sessions,
            int startIndex,
            PrintStream err,
            Throwable failureHolder
    ) {
        for (int i = startIndex; i < sessions.size(); i++) {
            ShardSession session = sessions.get(i);
            String label = formatShardLabel(session);
            try {
                if (!session.connection().isClosed()) {
                    session.connection().rollback();
                    err.printf("  [ROLLED BACK] %s%n", label);
                }
            } catch (SQLException rbEx) {
                err.printf("  [WARN] Rollback failed on %s: %s%n", label, rbEx.getMessage());
                if (failureHolder != null) {
                    failureHolder.addSuppressed(rbEx);
                }
            }
        }
    }

    private static Connection openConnection(String jdbcUrl, String username, String password) throws SQLException {
        if ((username == null || username.isEmpty()) && (password == null || password.isEmpty())) {
            return DriverManager.getConnection(jdbcUrl);
        }
        return DriverManager.getConnection(jdbcUrl, username, password != null ? password : "");
    }

    private static Map<String, ShardTarget> loadValidatedSixteenTargets(Path mappingFile) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        Map<String, ShardTarget> raw;
        try (InputStream in = Files.newInputStream(mappingFile)) {
            raw = mapper.readValue(in, new TypeReference<>() {
            });
        }

        Map<String, ShardTarget> normalized = new LinkedHashMap<>(16);
        for (Map.Entry<String, ShardTarget> entry : raw.entrySet()) {
            String key = ShardRoutingContext.normalizeShardKey(entry.getKey());
            normalized.put(key, entry.getValue());
        }

        Map<String, ShardTarget> ordered = new LinkedHashMap<>(16);
        for (String expectedKey : ShardRoutingContext.ALL_SHARD_KEYS) {
            ShardTarget target = normalized.get(expectedKey);
            if (target == null) {
                throw new IllegalArgumentException(
                        "Missing shard key '" + expectedKey + "' in mapping file: " + mappingFile
                );
            }
            ordered.put(expectedKey, target);
        }
        return ordered;
    }

    static CliOptions parseArgs(String[] args) {
        boolean help = false;
        List<String> sqlParts = new ArrayList<>();
        String mappingPath = null;
        String username = null;
        String password = null;
        String envPath = DEFAULT_ENV_FILE;

        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("--migrate-sql".equals(arg)) {
                    continue;
                }
                switch (arg) {
                    case "-h", "--help" -> help = true;
                    case "-q", "-c", "--sql", "--query" -> sqlParts.add(requireValue(args, ++i, arg));
                    case "-m", "--mapping" -> mappingPath = requireValue(args, ++i, arg);
                    case "-u", "--user", "--username" -> username = requireValue(args, ++i, arg);
                    case "-p", "--password" -> password = requireValue(args, ++i, arg);
                    case "-e", "--env" -> envPath = requireValue(args, ++i, arg);
                    default -> {
                        if (arg.startsWith("--sql=") || arg.startsWith("--query=")) {
                            sqlParts.add(arg.substring(arg.indexOf('=') + 1));
                        } else if (arg.startsWith("--mapping=")) {
                            mappingPath = arg.substring("--mapping=".length());
                        } else if (arg.startsWith("--user=")) {
                            username = arg.substring("--user=".length());
                        } else if (arg.startsWith("--username=")) {
                            username = arg.substring("--username=".length());
                        } else if (arg.startsWith("--password=")) {
                            password = arg.substring("--password=".length());
                        } else if (arg.startsWith("--env=")) {
                            envPath = arg.substring("--env=".length());
                        } else if (arg.startsWith("-")) {
                            throw new IllegalArgumentException("Unknown option: " + arg);
                        } else {
                            sqlParts.add(arg);
                        }
                    }
                }
            }
        }

        if (help) {
            return new CliOptions(true, null, null, null, null);
        }

        String inlineSql = sqlParts.isEmpty() ? null : String.join("\n", sqlParts);

        Map<String, String> dotEnv = loadDotEnvIfPresent(Path.of(envPath));

        String resolvedMapping = firstNonBlank(
                mappingPath,
                System.getenv("SHARDING_MAPPING_FILE"),
                dotEnv.get("SHARDING_MAPPING_FILE"),
                DEFAULT_MAPPING_FILE
        );
        if (!Files.isRegularFile(Path.of(resolvedMapping)) && Files.isRegularFile(Path.of(DEFAULT_MAPPING_FILE))) {
            resolvedMapping = DEFAULT_MAPPING_FILE;
        }

        String resolvedUser = firstNonBlank(
                username,
                System.getenv("DB_USERNAME"),
                System.getenv("POSTGRES_USER"),
                dotEnv.get("DB_USERNAME"),
                dotEnv.get("POSTGRES_USER"),
                "travel_user"
        );

        String resolvedPassword = firstNonNull(
                password,
                System.getenv("DB_PASSWORD"),
                System.getenv("POSTGRES_PASSWORD"),
                dotEnv.get("DB_PASSWORD"),
                dotEnv.get("POSTGRES_PASSWORD"),
                ""
        );

        return new CliOptions(
                false,
                inlineSql,
                Path.of(resolvedMapping),
                resolvedUser,
                resolvedPassword
        );
    }

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for option " + flag);
        }
        return args[index];
    }

    private static Map<String, String> loadDotEnvIfPresent(Path envFile) {
        Map<String, String> values = new HashMap<>();
        if (envFile == null || !Files.isRegularFile(envFile)) {
            return values;
        }
        try {
            for (String rawLine : Files.readAllLines(envFile, StandardCharsets.UTF_8)) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                String val = line.substring(eq + 1).trim();
                if (val.length() >= 2
                        && ((val.startsWith("\"") && val.endsWith("\""))
                        || (val.startsWith("'") && val.endsWith("'")))) {
                    val = val.substring(1, val.length() - 1);
                }
                values.put(key, val);
            }
        } catch (IOException ignored) {
        }
        return values;
    }

    private static String stripBom(String text) {
        if (text != null && !text.isEmpty() && text.charAt(0) == '\uFEFF') {
            return text.substring(1);
        }
        return text;
    }

    private static String formatShardLabel(ShardSession session) {
        String db = session.database() != null ? session.database() : ("db_" + session.shardKey());
        return "shard[" + session.shardKey() + "] (" + db + " @ " + session.jdbcUrl() + ")";
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return null;
    }

    private static String firstNonNull(String... candidates) {
        for (String c : candidates) {
            if (c != null) {
                return c;
            }
        }
        return "";
    }

    private static void printUsage(PrintStream stream) {
        stream.println("""
                Usage:
                  shard-migrate                          (interactive user input from console or piped stdin)
                  shard-migrate "<SQL script>"           (inline user SQL argument)
                  shard-migrate --sql "<SQL script>"     (explicit inline SQL option)

                Interactive Input:
                  Type or paste multi-line SQL and finish with '\\go' (or 'GO') on a new line,
                  or send EOF (Ctrl+Z then Enter on Windows / Ctrl+D on Linux & macOS).

                Options:
                  -q, -c, --sql <sql>         Inline SQL script to execute across all 16 databases
                  -m, --mapping <json-file>   Path to mapping.json (default: mapping.json)
                  -u, --user <username>       Database username (default: POSTGRES_USER / DB_USERNAME from env or .env)
                  -p, --password <password>   Database password (default: POSTGRES_PASSWORD / DB_PASSWORD from env or .env)
                  -e, --env <env-file>        Optional .env file for credentials (default: .env)
                  -h, --help                  Show this help message
                """);
    }

    record CliOptions(
            boolean help,
            String inlineSql,
            Path mappingFile,
            String username,
            String password
    ) {
    }

    private record ShardSession(
            String shardKey,
            String database,
            String jdbcUrl,
            Connection connection
    ) {
    }
}
