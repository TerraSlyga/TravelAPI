package sumdu.edu.ua.travelapi.sharding;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "travelapi.sharding.enabled=true",
        "travelapi.sharding.mapping-file=classpath:test-mapping.json",
        "travelapi.sharding.username=sa",
        "travelapi.sharding.password=",
        "travelapi.sharding.driver-class-name=org.h2.Driver",
        "travelapi.sharding.maximum-pool-size=4",
        "travelapi.sharding.minimum-idle=1",
        "travelapi.cache.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none"
})
@AutoConfigureMockMvc
class ShardedRoutingIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ShardRoutingDataSource shardRoutingDataSource;

    @BeforeEach
    void initAllSixteenShardSchemas() throws Exception {
        assertThat(shardRoutingDataSource.getShardPools()).hasSize(16);
        for (DataSource shardPool : shardRoutingDataSource.getShardPools().values()) {
            try (Connection conn = shardPool.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("""
                        CREATE TABLE IF NOT EXISTS travel_plans (
                            id UUID PRIMARY KEY,
                            title VARCHAR(200) NOT NULL,
                            description TEXT,
                            start_date DATE,
                            end_date DATE,
                            budget DECIMAL(10, 2),
                            currency VARCHAR(3) NOT NULL DEFAULT 'USD',
                            is_public BOOLEAN NOT NULL DEFAULT FALSE,
                            version INTEGER NOT NULL DEFAULT 1,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                            updated_at TIMESTAMP WITH TIME ZONE NOT NULL
                        )
                        """);
                stmt.execute("""
                        CREATE TABLE IF NOT EXISTS locations (
                            id UUID PRIMARY KEY,
                            travel_plan_id UUID NOT NULL REFERENCES travel_plans(id) ON DELETE CASCADE,
                            name VARCHAR(200) NOT NULL,
                            address TEXT,
                            latitude DECIMAL(10, 6),
                            longitude DECIMAL(11, 6),
                            visit_order INTEGER,
                            arrival_date TIMESTAMP WITH TIME ZONE,
                            departure_date TIMESTAMP WITH TIME ZONE,
                            budget DECIMAL(10, 2),
                            notes TEXT,
                            version INTEGER NOT NULL DEFAULT 1,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                            CONSTRAINT unique_plan_order UNIQUE (travel_plan_id, visit_order)
                        )
                        """);
                stmt.execute("DELETE FROM locations");
                stmt.execute("DELETE FROM travel_plans");
            }
        }
    }

    @Test
    void mappingJsonConfiguresSixteenDatabasesAcrossFourPostgresServices() throws Exception {
        Map<String, ShardTarget> prodMapping = objectMapper.readValue(
                Files.readString(Path.of("mapping.json")),
                new TypeReference<>() {
                }
        );

        assertThat(prodMapping).hasSize(16);
        assertThat(prodMapping.keySet()).containsExactlyElementsOf(ShardRoutingContext.ALL_SHARD_KEYS);

        Set<String> services = new HashSet<>();
        Set<String> databases = new HashSet<>();
        for (String key : ShardRoutingContext.ALL_SHARD_KEYS) {
            ShardTarget target = prodMapping.get(key);
            assertThat(target.database()).isEqualTo("db_" + key);
            assertThat(target.localPort()).isBetween(5432, 5435);
            assertThat(target.resolveJdbcUrl()).endsWith("/db_" + key);
            services.add(target.service());
            databases.add(target.database());
        }

        assertThat(services).containsExactlyInAnyOrder("postgres_00", "postgres_01", "postgres_02", "postgres_03");
        assertThat(databases).hasSize(16);
    }

    @Test
    void routesTravelPlansByLastUuidHexCharacterAndColocatesLocationsInSameShardDatabase() throws Exception {
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("healthy"));

        int totalPlans = 24;
        for (int i = 1; i <= totalPlans; i++) {
            MvcResult planRes = mockMvc.perform(post("/api/travel-plans")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "title": "Sharded Trip #%d",
                                      "budget": 1500.00,
                                      "currency": "EUR"
                                    }
                                    """.formatted(i)))
                    .andExpect(status().isCreated())
                    .andReturn();

            JsonNode planJson = objectMapper.readTree(planRes.getResponse().getContentAsString());
            UUID planId = UUID.fromString(planJson.get("id").asString());
            String expectedShard = ShardRoutingContext.shardKeyForUuid(planId);
            assertThat(expectedShard).isEqualTo(planId.toString().substring(planId.toString().length() - 1));

            // Verify travel plan exists ONLY in the target shard matching its last UUID character
            for (Map.Entry<String, DataSource> shardEntry : shardRoutingDataSource.getShardPools().entrySet()) {
                int count = countRows(shardEntry.getValue(), "SELECT COUNT(*) FROM travel_plans WHERE id = ?", planId);
                if (shardEntry.getKey().equals(expectedShard)) {
                    assertThat(count).isEqualTo(1);
                } else {
                    assertThat(count).isZero();
                }
            }

            // Add two locations and verify they are stored in the EXACT SAME shard database as their travel plan
            MvcResult loc1Res = mockMvc.perform(post("/api/travel-plans/" + planId + "/locations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"name": "Stop 1 for Plan %d", "budget": 50.00}
                                    """.formatted(i)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.visit_order").value(1))
                    .andReturn();

            UUID loc1Id = UUID.fromString(
                    objectMapper.readTree(loc1Res.getResponse().getContentAsString()).get("id").asString()
            );

            mockMvc.perform(post("/api/travel-plans/" + planId + "/locations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"name": "Stop 2 for Plan %d", "budget": 75.00}
                                    """.formatted(i)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.visit_order").value(2));

            // Location must reside in the same shard DB as its parent TravelPlan (and nowhere else)
            for (Map.Entry<String, DataSource> shardEntry : shardRoutingDataSource.getShardPools().entrySet()) {
                int locCount = countRows(
                        shardEntry.getValue(),
                        "SELECT COUNT(*) FROM locations WHERE travel_plan_id = ?",
                        planId
                );
                if (shardEntry.getKey().equals(expectedShard)) {
                    assertThat(locCount).isEqualTo(2);
                } else {
                    assertThat(locCount).isZero();
                }
            }

            // Direct location edit & plan fetch & plan update must all route to that same shard
            mockMvc.perform(put("/api/locations/" + loc1Id)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"name": "Updated Stop 1", "version": 1}
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.version").value(2));

            mockMvc.perform(get("/api/travel-plans/" + planId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.locations.length()").value(2))
                    .andExpect(jsonPath("$.locations[0].name").value("Updated Stop 1"));
        }

        // Cross-shard listing aggregates all 24 plans across the 16 pools
        mockMvc.perform(get("/api/travel-plans"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(totalPlans));

        // Cross-shard pagination slices accurately
        MvcResult pageRes = mockMvc.perform(get("/api/travel-plans?page=0&size=10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(10))
                .andReturn();

        UUID firstListedId = UUID.fromString(
                objectMapper.readTree(pageRes.getResponse().getContentAsString()).get(0).get("id").asString()
        );
        String targetShard = ShardRoutingContext.shardKeyForUuid(firstListedId);

        // Cascade delete removes both plan and co-located locations from that shard
        mockMvc.perform(delete("/api/travel-plans/" + firstListedId))
                .andExpect(status().isNoContent());

        DataSource deletedPlanPool = shardRoutingDataSource.getShardPools().get(targetShard);
        assertThat(countRows(deletedPlanPool, "SELECT COUNT(*) FROM travel_plans WHERE id = ?", firstListedId))
                .isZero();
        assertThat(countRows(deletedPlanPool, "SELECT COUNT(*) FROM locations WHERE travel_plan_id = ?", firstListedId))
                .isZero();
    }

    private int countRows(DataSource ds, String sql, UUID id) throws Exception {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
