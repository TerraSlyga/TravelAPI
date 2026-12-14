package sumdu.edu.ua.travelapi.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import sumdu.edu.ua.travelapi.dto.CreateLocationRequest;
import sumdu.edu.ua.travelapi.dto.LocationResponse;
import sumdu.edu.ua.travelapi.dto.UpdateLocationRequest;
import sumdu.edu.ua.travelapi.exception.OptimisticLockConflictException;
import sumdu.edu.ua.travelapi.service.LocationService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class TravelAndLocationEndpointsTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private LocationService locationService;

    @Test
    void travelPlanCrudAndOptimisticLockingPreserveCommittedEdits() throws Exception {
        MvcResult createRes = mockMvc.perform(post("/api/travel-plans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Test European Journey",
                                  "description": "Comprehensive scenario",
                                  "start_date": "2025-06-01",
                                  "end_date": "2025-06-15",
                                  "budget": 2500.00,
                                  "currency": "EUR",
                                  "is_public": true
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(jsonPath("$.title").value("Test European Journey"))
                .andExpect(jsonPath("$.version").value(1))
                .andReturn();

        JsonNode createdJson = objectMapper.readTree(createRes.getResponse().getContentAsString());
        String planId = createdJson.get("id").asString();

        mockMvc.perform(get("/api/travel-plans/" + planId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(planId))
                .andExpect(jsonPath("$.locations").isArray());

        mockMvc.perform(put("/api/travel-plans/" + planId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Updated European Journey",
                                  "description": "Modified during test",
                                  "budget": 2800.00,
                                  "version": 1
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Updated European Journey"))
                .andExpect(jsonPath("$.version").value(2));

        mockMvc.perform(put("/api/travel-plans/" + planId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Stale Overwrite Attempt",
                                  "version": 1
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error", containsString("Conflict")))
                .andExpect(jsonPath("$.error", containsString("modified")))
                .andExpect(jsonPath("$.current_version").value(2));

        mockMvc.perform(get("/api/travel-plans/" + planId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Updated European Journey"))
                .andExpect(jsonPath("$.version").value(2));

        mockMvc.perform(delete("/api/travel-plans/" + planId))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/travel-plans/" + planId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error", containsString("not found")));
    }

    @Test
    void locationLifecycleAutoOrdersUpdatesAndDeletesCleanly() throws Exception {
        MvcResult planRes = mockMvc.perform(post("/api/travel-plans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title": "Paris Itinerary"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String planId = objectMapper.readTree(planRes.getResponse().getContentAsString()).get("id").asString();

        MvcResult stop1Res = mockMvc.perform(post("/api/travel-plans/" + planId + "/locations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Eiffel Tower",
                                  "latitude": 48.8584,
                                  "longitude": 2.2945,
                                  "arrival_date": "2025-06-02T09:00:00Z",
                                  "departure_date": "2025-06-02T12:00:00Z",
                                  "budget": 25.00
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.visit_order").value(1))
                .andExpect(jsonPath("$.travel_plan_id").value(planId))
                .andReturn();
        String stop1Id = objectMapper.readTree(stop1Res.getResponse().getContentAsString()).get("id").asString();

        MvcResult stop2Res = mockMvc.perform(post("/api/travel-plans/" + planId + "/locations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Louvre Museum", "budget": 15.00}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.visit_order").value(2))
                .andReturn();
        String stop2Id = objectMapper.readTree(stop2Res.getResponse().getContentAsString()).get("id").asString();

        mockMvc.perform(post("/api/travel-plans/" + planId + "/locations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Arc de Triomphe", "budget": 12.00}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.visit_order").value(3));

        mockMvc.perform(put("/api/locations/" + stop1Id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Eiffel Tower (Night Visit)",
                                  "budget": 30.00,
                                  "notes": "Night illumination",
                                  "version": 1
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Eiffel Tower (Night Visit)"))
                .andExpect(jsonPath("$.budget").value(30.00))
                .andExpect(jsonPath("$.version").value(2));

        mockMvc.perform(put("/api/locations/" + stop1Id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Stale Overwrite Attempt",
                                  "budget": 999.00,
                                  "version": 1
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error", containsString("Conflict")))
                .andExpect(jsonPath("$.error", containsString("modified")))
                .andExpect(jsonPath("$.current_version").value(2));

        mockMvc.perform(delete("/api/locations/" + stop2Id))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/api/travel-plans/" + planId + "/locations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Montmartre"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.visit_order").value(4));

        mockMvc.perform(get("/api/travel-plans"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].location_count").value(3));

        mockMvc.perform(delete("/api/travel-plans/" + planId))
                .andExpect(status().isNoContent());
    }

    @Test
    void concurrentLocationInsertionsReceiveDistinctSequentialVisitOrders() throws Exception {
        MvcResult planRes = mockMvc.perform(post("/api/travel-plans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title": "Concurrency Stress Plan"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        UUID planId = UUID.fromString(
                objectMapper.readTree(planRes.getResponse().getContentAsString()).get("id").asString()
        );

        int workerCount = 10;
        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        CountDownLatch readyGate = new CountDownLatch(workerCount);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<LocationResponse>> futures = new ArrayList<>();

        for (int idx = 1; idx <= workerCount; idx++) {
            final int stopNum = idx;
            Callable<LocationResponse> task = () -> {
                readyGate.countDown();
                assertThat(startGate.await(5, TimeUnit.SECONDS)).isTrue();
                CreateLocationRequest req = new CreateLocationRequest(
                        "Stop #" + stopNum,
                        null,
                        null,
                        null,
                        null,
                        null,
                        new BigDecimal("10.00"),
                        null
                );
                return locationService.appendStop(planId, req);
            };
            futures.add(pool.submit(task));
        }

        assertThat(readyGate.await(5, TimeUnit.SECONDS)).isTrue();
        startGate.countDown();

        List<Integer> assignedOrders = new ArrayList<>();
        for (Future<LocationResponse> future : futures) {
            assignedOrders.add(future.get(10, TimeUnit.SECONDS).visitOrder());
        }
        pool.shutdown();

        assertThat(assignedOrders)
                .hasSize(workerCount)
                .doesNotHaveDuplicates()
                .containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);

        UUID targetStopId = futures.getFirst().get().id();
        ExecutorService editPool = Executors.newFixedThreadPool(workerCount);
        CountDownLatch editReady = new CountDownLatch(workerCount);
        CountDownLatch editGo = new CountDownLatch(1);
        List<Future<Boolean>> editOutcomes = new ArrayList<>();

        for (int idx = 1; idx <= workerCount; idx++) {
            final int editorId = idx;
            editOutcomes.add(editPool.submit(() -> {
                editReady.countDown();
                assertThat(editGo.await(5, TimeUnit.SECONDS)).isTrue();
                try {
                    locationService.editStop(targetStopId, new UpdateLocationRequest(
                            "Edited by #" + editorId,
                            null,
                            null,
                            null,
                            null,
                            null,
                            new BigDecimal("42.00"),
                            "Editor " + editorId,
                            1
                    ));
                    return true;
                } catch (OptimisticLockConflictException conflict) {
                    assertThat(conflict.getCurrentVersion()).isEqualTo(2);
                    return false;
                }
            }));
        }

        assertThat(editReady.await(5, TimeUnit.SECONDS)).isTrue();
        editGo.countDown();

        int winners = 0;
        int conflicts = 0;
        for (Future<Boolean> outcome : editOutcomes) {
            if (outcome.get(10, TimeUnit.SECONDS)) {
                winners++;
            } else {
                conflicts++;
            }
        }
        editPool.shutdown();

        assertThat(winners).isEqualTo(1);
        assertThat(conflicts).isEqualTo(workerCount - 1);

        mockMvc.perform(delete("/api/travel-plans/" + planId))
                .andExpect(status().isNoContent());
    }

    @Test
    void validationXssAndSqlInjectionGuardsEnforceContract() throws Exception {
        mockMvc.perform(post("/api/travel-plans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title": "   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Validation error"));

        mockMvc.perform(post("/api/travel-plans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title": "Bad Dates", "start_date": "2025-13-45"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Validation error"));

        mockMvc.perform(post("/api/travel-plans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title": "Bad Precision", "budget": 1000.123}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Validation error"));

        mockMvc.perform(post("/api/travel-plans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title": "<script>alert('xss')</script>"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Validation error"));

        MvcResult sanitizedRes = mockMvc.perform(post("/api/travel-plans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "<script>alert(1)</script>Rome Trip'; DROP TABLE travel_plans;--",
                                  "description": "<img src=x onerror=alert(1)>Colosseum tour"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value("Rome Trip'; DROP TABLE travel_plans;--"))
                .andExpect(jsonPath("$.description").value("Colosseum tour"))
                .andReturn();
        String planId = objectMapper.readTree(sanitizedRes.getResponse().getContentAsString()).get("id").asString();

        mockMvc.perform(get("/api/travel-plans/' OR 1=1--"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Validation error"));

        mockMvc.perform(post("/api/travel-plans/00000000-0000-0000-0000-000000000000/locations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Orphan"}
                                """))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/travel-plans/" + planId + "/locations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Bad Coords", "latitude": 95.0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Validation error"));

        mockMvc.perform(delete("/api/travel-plans/" + planId))
                .andExpect(status().isNoContent());
    }
}
