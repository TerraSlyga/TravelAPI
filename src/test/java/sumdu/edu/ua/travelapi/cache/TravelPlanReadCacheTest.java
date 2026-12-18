package sumdu.edu.ua.travelapi.cache;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import sumdu.edu.ua.travelapi.dto.TravelPlanDetailsResponse;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class TravelPlanReadCacheTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TravelPlanReadCache readCache;

    @BeforeEach
    void resetCache() {
        readCache.clearAll();
    }

    @Test
    void writeThroughRefreshesOnPlanAndLocationVersionBumpsAndEvictsOnDelete() throws Exception {
        // 1. Create plan -> write-through populates detail cache (version = 1) and invalidates list cache
        MvcResult createdRes = mockMvc.perform(post("/api/travel-plans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Cached Alpine Route",
                                  "description": "Initial version",
                                  "budget": 1500.00,
                                  "currency": "EUR",
                                  "is_public": true
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();

        String planId = objectMapper.readTree(createdRes.getResponse().getContentAsString()).get("id").asString();
        long hitsBeforeFirstGet = readCache.snapshotStats().detailHits();

        // First GET hits the write-through cache immediately without a DB miss
        mockMvc.perform(get("/api/travel-plans/" + planId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Cached Alpine Route"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.locations.length()").value(0));

        assertThat(readCache.snapshotStats().detailHits()).isEqualTo(hitsBeforeFirstGet + 1);

        // Warm the list cache and confirm subsequent list read is a cache hit
        mockMvc.perform(get("/api/travel-plans")).andExpect(status().isOk());
        long listHitsBefore = readCache.snapshotStats().listHits();
        mockMvc.perform(get("/api/travel-plans")).andExpect(status().isOk());
        assertThat(readCache.snapshotStats().listHits()).isEqualTo(listHitsBefore + 1);

        // 2. Append location -> refreshes parent plan detail cache & invalidates list cache (location_count = 1)
        MvcResult locRes = mockMvc.perform(post("/api/travel-plans/" + planId + "/locations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Zermatt Basecamp", "budget": 200.00}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String locId = objectMapper.readTree(locRes.getResponse().getContentAsString()).get("id").asString();

        mockMvc.perform(get("/api/travel-plans/" + planId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.locations.length()").value(1))
                .andExpect(jsonPath("$.locations[0].name").value("Zermatt Basecamp"))
                .andExpect(jsonPath("$.locations[0].version").value(1));

        // 3. PUT location (version 1 -> 2) -> write-through updates nested location inside cached plan
        mockMvc.perform(put("/api/locations/" + locId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Zermatt Summit Camp", "budget": 260.00, "version": 1}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));

        mockMvc.perform(get("/api/travel-plans/" + planId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.locations[0].name").value("Zermatt Summit Camp"))
                .andExpect(jsonPath("$.locations[0].version").value(2));

        // 4. PUT plan (version 1 -> 2) -> write-through refreshes plan version while preserving updated location
        mockMvc.perform(put("/api/travel-plans/" + planId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Cached Alpine Route v2",
                                  "description": "Updated plan metadata",
                                  "budget": 1800.00,
                                  "currency": "EUR",
                                  "is_public": true,
                                  "version": 1
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));

        // Stale PUT (version 1) fails with 409 and MUST NOT corrupt cached version 2
        mockMvc.perform(put("/api/travel-plans/" + planId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title": "Stale Title", "version": 1}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.current_version").value(2));

        mockMvc.perform(get("/api/travel-plans/" + planId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Cached Alpine Route v2"))
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.locations[0].name").value("Zermatt Summit Camp"))
                .andExpect(jsonPath("$.locations[0].version").value(2));

        // 5. DELETE location -> refreshes parent plan detail cache (locations becomes empty)
        mockMvc.perform(delete("/api/locations/" + locId))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/travel-plans/" + planId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.locations.length()").value(0));

        // 6. DELETE plan -> evicts plan from detail cache so GET immediately returns 404
        mockMvc.perform(delete("/api/travel-plans/" + planId))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/travel-plans/" + planId))
                .andExpect(status().isNotFound());
    }

    @Test
    void boundedLruEvictsLeastRecentlyUsedEntriesAndGuardsAgainstStaleVersionOverwrite() {
        // 32 active users * 2 plans = 64 max detail entries (minimum floor is 64)
        TravelPlanReadCache bounded = new TravelPlanReadCache(
                new TravelPlanCacheProperties(true, 32, 2, 8, Duration.ofMinutes(5))
        );

        UUID firstId = UUID.randomUUID();
        bounded.refreshPlanAfterCommit(firstId, sampleSnapshot(firstId, 1, "Plan-0"));

        for (int i = 1; i <= 70; i++) {
            UUID id = UUID.randomUUID();
            bounded.refreshPlanAfterCommit(id, sampleSnapshot(id, 1, "Plan-" + i));
        }

        assertThat(bounded.snapshotStats().detailEntries()).isEqualTo(64);

        // firstId was eldest and never touched, so reading it triggers dbLoader (cache miss)
        boolean[] dbLoaded = {false};
        bounded.getOrLoadPlanDetails(firstId, () -> {
            dbLoaded[0] = true;
            return sampleSnapshot(firstId, 2, "Reloaded-v2");
        });
        assertThat(dbLoaded[0]).isTrue();

        // Attempting to write-through an older version (v1) must not overwrite cached v2
        bounded.refreshPlanAfterCommit(firstId, sampleSnapshot(firstId, 1, "Stale-v1"));
        TravelPlanDetailsResponse current = bounded.getOrLoadPlanDetails(firstId, () -> {
            throw new AssertionError("Should hit cache");
        });
        assertThat(current.version()).isEqualTo(2);
        assertThat(current.title()).isEqualTo("Reloaded-v2");
    }

    private static TravelPlanDetailsResponse sampleSnapshot(UUID id, int version, String title) {
        return TravelPlanDetailsResponse.builder()
                .id(id)
                .title(title)
                .budget(new BigDecimal("500.00"))
                .currency("USD")
                .isPublic(true)
                .version(version)
                .createdAt(OffsetDateTime.now())
                .updatedAt(OffsetDateTime.now())
                .locations(List.of())
                .build();
    }
}
