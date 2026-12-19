package sumdu.edu.ua.travelapi.sharding.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sumdu.edu.ua.travelapi.sharding.ShardRoutingContext;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ShardSqlMigrationCliTest {

    @TempDir
    private Path tempDir;

    private Path mappingFile;
    private Map<String, String> jdbcUrls;

    @BeforeEach
    void setUpSixteenIsolatedDatabases() throws Exception {
        String runId = UUID.randomUUID().toString().replace("-", "");
        jdbcUrls = new LinkedHashMap<>(16);
        StringBuilder json = new StringBuilder("{\n");

        for (int i = 0; i < ShardRoutingContext.ALL_SHARD_KEYS.size(); i++) {
            String key = ShardRoutingContext.ALL_SHARD_KEYS.get(i);
            String url = "jdbc:h2:mem:cli_shard_" + runId + "_" + key
                    + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
            jdbcUrls.put(key, url);

            try (Connection conn = DriverManager.getConnection(url, "sa", "");
                 Statement stmt = conn.createStatement()) {
                stmt.execute("""
                        CREATE TABLE migration_audit (
                            id INT PRIMARY KEY,
                            note VARCHAR(100) NOT NULL
                        )
                        """);
            }

            json.append("  \"").append(key).append("\": { \"database\": \"db_").append(key)
                    .append("\", \"url\": \"").append(url).append("\" }");
            if (i < ShardRoutingContext.ALL_SHARD_KEYS.size() - 1) {
                json.append(",");
            }
            json.append("\n");
        }
        json.append("}\n");

        mappingFile = tempDir.resolve("mapping.json");
        Files.writeString(mappingFile, json.toString(), StandardCharsets.UTF_8);
    }

    @Test
    void commitsInteractiveUserSqlInputAcrossAllSixteenDatabasesWhenAllSucceed() throws Exception {
        String userTypedSql = """
                INSERT INTO migration_audit (id, note) VALUES (1, 'step-one');
                INSERT INTO migration_audit (id, note) VALUES (2, 'step-two');
                UPDATE migration_audit SET note = 'step-two-updated' WHERE id = 2;
                \\go
                INSERT INTO migration_audit (id, note) VALUES (3, 'ignored-after-go');
                """;

        ByteArrayInputStream stdin = new ByteArrayInputStream(userTypedSql.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int exitCode = ShardSqlMigrationCli.run(
                new String[]{
                        "--mapping", mappingFile.toString(),
                        "--user", "sa",
                        "--password", ""
                },
                stdin,
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );

        assertThat(exitCode).isZero();
        assertThat(errBuf.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(outBuf.toString(StandardCharsets.UTF_8)).contains("SUCCESS: Committed SQL script");

        for (String key : ShardRoutingContext.ALL_SHARD_KEYS) {
            try (Connection conn = DriverManager.getConnection(jdbcUrls.get(key), "sa", "");
                 Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM migration_audit WHERE note LIKE 'step-%'")) {
                rs.next();
                assertThat(rs.getInt(1))
                        .as("Shard %s should have both committed rows", key)
                        .isEqualTo(2);
            }
        }
    }

    @Test
    void rollsBackAllSixteenDatabasesWhenUserSqlFailsOnFinalShard() throws Exception {
        // Pre-insert id=99 ONLY on the very last shard ('f') so shards '0'..'e' succeed and shard 'f' fails
        try (Connection connF = DriverManager.getConnection(jdbcUrls.get("f"), "sa", "");
             Statement stmt = connF.createStatement()) {
            stmt.execute("INSERT INTO migration_audit (id, note) VALUES (99, 'preexisting-conflict-on-f')");
        }

        String userSql = """
                INSERT INTO migration_audit (id, note) VALUES (10, 'should-rollback');
                INSERT INTO migration_audit (id, note) VALUES (99, 'triggers-pk-violation-on-shard-f');
                """;

        ByteArrayInputStream stdin = new ByteArrayInputStream(userSql.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int exitCode = ShardSqlMigrationCli.run(
                new String[]{
                        "--mapping", mappingFile.toString(),
                        "--user", "sa",
                        "--password", ""
                },
                stdin,
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );

        assertThat(exitCode).isEqualTo(1);
        String stderr = errBuf.toString(StandardCharsets.UTF_8);
        assertThat(stderr)
                .contains("shard[f]")
                .contains("Rolling back transactions across 16 open shard connection(s)");

        for (String key : ShardRoutingContext.ALL_SHARD_KEYS) {
            try (Connection conn = DriverManager.getConnection(jdbcUrls.get(key), "sa", "");
                 Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM migration_audit WHERE id = 10")) {
                rs.next();
                assertThat(rs.getInt(1))
                        .as("Row id=10 must be rolled back on shard %s", key)
                        .isZero();
            }
        }
    }

    @Test
    void supportsInlineUserSqlArgument() throws Exception {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int exitCode = ShardSqlMigrationCli.run(
                new String[]{
                        "INSERT INTO migration_audit (id, note) VALUES (7, 'inline-input');",
                        "--mapping", mappingFile.toString(),
                        "--user", "sa",
                        "--password", ""
                },
                new ByteArrayInputStream(new byte[0]),
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );

        assertThat(exitCode).isZero();
        for (String key : ShardRoutingContext.ALL_SHARD_KEYS) {
            try (Connection conn = DriverManager.getConnection(jdbcUrls.get(key), "sa", "");
                 Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM migration_audit WHERE id = 7")) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }
    }
}
