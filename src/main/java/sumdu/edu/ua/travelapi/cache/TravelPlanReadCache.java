package sumdu.edu.ua.travelapi.cache;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import sumdu.edu.ua.travelapi.dto.LocationResponse;
import sumdu.edu.ua.travelapi.dto.TravelPlanDetailsResponse;
import sumdu.edu.ua.travelapi.dto.TravelPlanSummaryResponse;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Thread-safe, zero-dependency, bounded LRU read cache for TravelPlan details and list views,
 * tailored to TravelAPI's single-instance multi-threaded Tomcat + 20-connection HikariCP execution model:
 *
 * 1. Capacity sized around active user concurrency:
 *    {@code activeUsers * plansPerActiveUser} detail entries (default 1200 * 2 = 2400 plans)
 *    plus an in-memory write-through summary index (up to {@code maxDetailEntries * 5 = 12,000} plans,
 *    falling back to {@code listPagesCapacity} bounded LRU pages if exceeded).
 * 2. Single-flight stampede protection:
 *    Concurrent cache misses for the same {@code planId} or summary list share a single in-flight
 *    {@link CompletableFuture}, preventing thundering-herd exhaustion of HikariCP's 20 DB connections.
 * 3. Zero-extra-SQL write-through refresh & invalidation:
 *    All mutations ({@code POST/PUT/DELETE} on plans and locations) apply write-through updates or
 *    evictions inside {@code TransactionSynchronization.afterCommit()} with monotonic version guards
 *    and mutation epoch stamps, preventing dirty reads on rollback and preventing stale concurrent
 *    reads from overwriting newer versions or resurrecting deleted plans.
 */
@Component
@EnableConfigurationProperties(TravelPlanCacheProperties.class)
public class TravelPlanReadCache {

    private static final Comparator<LocationResponse> LOCATION_ORDER_COMPARATOR =
            Comparator.comparing(
                    LocationResponse::visitOrder,
                    Comparator.nullsLast(Integer::compareTo)
            ).thenComparing(
                    LocationResponse::createdAt,
                    Comparator.nullsLast(OffsetDateTime::compareTo)
            );

    private static final Comparator<TravelPlanSummaryResponse> SUMMARY_ORDER_COMPARATOR =
            Comparator.comparing(
                    TravelPlanSummaryResponse::updatedAt,
                    Comparator.nullsLast(Comparator.reverseOrder())
            );

    private final boolean enabled;
    private final int maxDetailEntries;
    private final int maxListEntries;
    private final int maxSummaryIndexPlans;
    private final long ttlNanos;

    private final ReentrantLock detailLock = new ReentrantLock();
    private final LinkedHashMap<UUID, StampedDetailsEntry> detailLru;
    private final LinkedHashMap<UUID, Long> recentInvalidationStamps;
    private final ConcurrentHashMap<UUID, CompletableFuture<TravelPlanDetailsResponse>> inFlightDetailLoads =
            new ConcurrentHashMap<>();

    private final ReentrantLock listLock = new ReentrantLock();
    private final Map<UUID, TravelPlanSummaryResponse> summaryById = new HashMap<>();
    private boolean summaryIndexReady = false;
    private long summaryIndexExpiresAtNanos = 0L;
    private List<TravelPlanSummaryResponse> materializedSortedSummaries = null;
    private CompletableFuture<List<TravelPlanSummaryResponse>> inFlightFullListLoad = null;

    private final LinkedHashMap<ListPageKey, StampedListEntry> fallbackPageLru;
    private final AtomicLong listMutationGeneration = new AtomicLong(1L);

    private final AtomicLong detailMutationSequence = new AtomicLong(1L);
    private final AtomicLong detailHits = new AtomicLong();
    private final AtomicLong detailMisses = new AtomicLong();
    private final AtomicLong listHits = new AtomicLong();
    private final AtomicLong listMisses = new AtomicLong();
    private final AtomicLong writeThroughRefreshes = new AtomicLong();
    private final AtomicLong evictionsAndInvalidations = new AtomicLong();

    @Autowired
    public TravelPlanReadCache(TravelPlanCacheProperties properties) {
        TravelPlanCacheProperties effective = properties != null
                ? properties
                : TravelPlanCacheProperties.defaults();
        this.enabled = effective.enabled();
        this.maxDetailEntries = effective.maxDetailEntries();
        this.maxListEntries = effective.listPagesCapacity();
        this.maxSummaryIndexPlans = Math.max(2000, this.maxDetailEntries * 5);
        this.ttlNanos = effective.ttl().toNanos();

        int maxTombstones = Math.max(256, this.maxDetailEntries * 2);
        this.detailLru = new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<UUID, StampedDetailsEntry> eldest) {
                boolean evict = size() > maxDetailEntries;
                if (evict) {
                    evictionsAndInvalidations.incrementAndGet();
                }
                return evict;
            }
        };
        this.recentInvalidationStamps = new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<UUID, Long> eldest) {
                return size() > maxTombstones;
            }
        };
        this.fallbackPageLru = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<ListPageKey, StampedListEntry> eldest) {
                return size() > maxListEntries;
            }
        };
    }

    /**
     * Reads a travel plan with all ordered locations from the LRU cache, coalescing concurrent misses
     * on the same {@code planId} into a single DB query.
     */
    public TravelPlanDetailsResponse getOrLoadPlanDetails(
            UUID planId,
            Supplier<TravelPlanDetailsResponse> dbLoader
    ) {
        if (!enabled) {
            return dbLoader.get();
        }

        detailLock.lock();
        try {
            StampedDetailsEntry cached = detailLru.get(planId);
            if (cached != null) {
                if (System.nanoTime() <= cached.expiresAtNanos()) {
                    detailHits.incrementAndGet();
                    return cached.payload();
                }
                detailLru.remove(planId);
            }
        } finally {
            detailLock.unlock();
        }

        boolean[] isLeader = {false};
        CompletableFuture<TravelPlanDetailsResponse> flight = inFlightDetailLoads.computeIfAbsent(planId, id -> {
            isLeader[0] = true;
            return new CompletableFuture<>();
        });

        if (!isLeader[0]) {
            detailHits.incrementAndGet();
            return unwrapFuture(flight);
        }

        detailMisses.incrementAndGet();
        try {
            long readStartStamp = detailMutationSequence.get();
            TravelPlanDetailsResponse loaded = freezeDetails(dbLoader.get());
            TravelPlanDetailsResponse resolved = loaded;

            detailLock.lock();
            try {
                Long lastInvalidatedAt = recentInvalidationStamps.get(planId);
                if (lastInvalidatedAt == null || lastInvalidatedAt <= readStartStamp) {
                    StampedDetailsEntry existing = detailLru.get(planId);
                    if (existing != null
                            && (existing.mutationStamp() > readStartStamp
                            || existing.payload().version() > loaded.version())) {
                        resolved = existing.payload();
                    } else {
                        detailLru.put(planId, new StampedDetailsEntry(
                                loaded,
                                readStartStamp,
                                System.nanoTime() + ttlNanos
                        ));
                    }
                }
            } finally {
                detailLock.unlock();
            }

            flight.complete(resolved);
            return resolved;
        } catch (Throwable ex) {
            flight.completeExceptionally(ex);
            throw propagate(ex);
        } finally {
            inFlightDetailLoads.remove(planId, flight);
        }
    }

    /**
     * Serves both unpaginated {@code GET /api/travel-plans} and paginated
     * {@code GET /api/travel-plans?page=p&size=s} from the write-through summary index
     * (with single-flight DB warming so concurrent list readers never stampede PostgreSQL).
     */
    public List<TravelPlanSummaryResponse> getOrLoadPlanList(
            Integer page,
            Integer size,
            Supplier<List<TravelPlanSummaryResponse>> fullListDbLoader,
            Supplier<List<TravelPlanSummaryResponse>> pageDbLoader
    ) {
        if (!enabled) {
            return page != null ? pageDbLoader.get() : fullListDbLoader.get();
        }

        CompletableFuture<List<TravelPlanSummaryResponse>> leaderFuture = null;
        CompletableFuture<List<TravelPlanSummaryResponse>> followerFuture = null;

        listLock.lock();
        try {
            long now = System.nanoTime();
            if (summaryIndexReady && now <= summaryIndexExpiresAtNanos) {
                listHits.incrementAndGet();
                return sliceSummariesLocked(page, size);
            }

            // If table size previously exceeded maxSummaryIndexPlans, check bounded page LRU
            ListPageKey pageKey = new ListPageKey(page, size);
            StampedListEntry cachedPage = fallbackPageLru.get(pageKey);
            if (cachedPage != null
                    && cachedPage.generation() == listMutationGeneration.get()
                    && now <= cachedPage.expiresAtNanos()) {
                listHits.incrementAndGet();
                return cachedPage.payload();
            }

            if (inFlightFullListLoad != null) {
                followerFuture = inFlightFullListLoad;
            } else {
                leaderFuture = new CompletableFuture<>();
                inFlightFullListLoad = leaderFuture;
            }
        } finally {
            listLock.unlock();
        }

        if (followerFuture != null) {
            listHits.incrementAndGet();
            List<TravelPlanSummaryResponse> fullList = unwrapFuture(followerFuture);
            return sliceFromList(fullList, page, size);
        }

        listMisses.incrementAndGet();
        try {
            long observedGen = listMutationGeneration.get();
            List<TravelPlanSummaryResponse> loadedAll = List.copyOf(fullListDbLoader.get());

            listLock.lock();
            try {
                if (listMutationGeneration.get() == observedGen) {
                    if (loadedAll.size() <= maxSummaryIndexPlans) {
                        summaryById.clear();
                        for (TravelPlanSummaryResponse item : loadedAll) {
                            summaryById.put(item.id(), item);
                        }
                        materializedSortedSummaries = loadedAll;
                        summaryIndexReady = true;
                        summaryIndexExpiresAtNanos = System.nanoTime() + ttlNanos;
                    } else {
                        summaryIndexReady = false;
                        summaryById.clear();
                        materializedSortedSummaries = null;
                        fallbackPageLru.put(
                                new ListPageKey(null, null),
                                new StampedListEntry(loadedAll, observedGen, System.nanoTime() + ttlNanos)
                        );
                    }
                }
            } finally {
                if (inFlightFullListLoad == leaderFuture) {
                    inFlightFullListLoad = null;
                }
                listLock.unlock();
            }

            leaderFuture.complete(loadedAll);
            return sliceFromList(loadedAll, page, size);
        } catch (Throwable ex) {
            listLock.lock();
            try {
                if (inFlightFullListLoad == leaderFuture) {
                    inFlightFullListLoad = null;
                }
            } finally {
                listLock.unlock();
            }
            leaderFuture.completeExceptionally(ex);
            throw propagate(ex);
        }
    }

    /**
     * Write-through refresh on {@code POST /api/travel-plans} or {@code PUT /api/travel-plans/{id}}.
     * Installs the fresh immutable plan details and updates the in-memory summary index after commit
     * with zero extra SQL queries.
     */
    public void refreshPlanAfterCommit(UUID planId, TravelPlanDetailsResponse freshSnapshot) {
        if (!enabled || planId == null || freshSnapshot == null) {
            return;
        }

        TravelPlanDetailsResponse frozen = freezeDetails(freshSnapshot);
        TravelPlanSummaryResponse summary = TravelPlanSummaryResponse.fromDetails(frozen);

        runAfterCommitOrNow(() -> {
            detailLock.lock();
            try {
                long commitStamp = detailMutationSequence.incrementAndGet();
                recentInvalidationStamps.put(planId, commitStamp);
                StampedDetailsEntry current = detailLru.get(planId);
                if (current == null || frozen.version() >= current.payload().version()) {
                    detailLru.put(planId, new StampedDetailsEntry(
                            frozen,
                            commitStamp,
                            System.nanoTime() + ttlNanos
                    ));
                    writeThroughRefreshes.incrementAndGet();
                }
            } finally {
                detailLock.unlock();
            }

            upsertSummaryEntry(summary);
        });
    }

    /**
     * Write-through refresh when only scalar metadata of a TravelPlan changed ({@code PUT /api/travel-plans/{id}}),
     * preserving already-cached ordered locations if present (or evicting detail entry for lazy reload if absent)
     * and updating the summary index in O(1) without extra SQL joins.
     */
    public void refreshPlanMetadataAfterCommit(TravelPlanDetailsResponse scalarPlanSnapshot) {
        if (!enabled || scalarPlanSnapshot == null || scalarPlanSnapshot.id() == null) {
            return;
        }

        UUID planId = scalarPlanSnapshot.id();

        runAfterCommitOrNow(() -> {
            long knownLocationCount = -1L;

            detailLock.lock();
            try {
                long commitStamp = detailMutationSequence.incrementAndGet();
                recentInvalidationStamps.put(planId, commitStamp);
                StampedDetailsEntry current = detailLru.get(planId);

                if (current != null) {
                    if (scalarPlanSnapshot.version() >= current.payload().version()) {
                        List<LocationResponse> preservedLocations = current.payload().locations();
                        knownLocationCount = preservedLocations.size();
                        TravelPlanDetailsResponse merged = withLocations(scalarPlanSnapshot, preservedLocations);
                        detailLru.put(planId, new StampedDetailsEntry(
                                merged,
                                commitStamp,
                                System.nanoTime() + ttlNanos
                        ));
                        writeThroughRefreshes.incrementAndGet();
                    } else {
                        knownLocationCount = current.payload().locations().size();
                    }
                }
            } finally {
                detailLock.unlock();
            }

            final long resolvedLocCount = knownLocationCount;
            listLock.lock();
            try {
                listMutationGeneration.incrementAndGet();
                fallbackPageLru.clear();
                if (summaryIndexReady) {
                    TravelPlanSummaryResponse prev = summaryById.get(planId);
                    long finalCount = resolvedLocCount >= 0
                            ? resolvedLocCount
                            : (prev != null ? prev.locationCount() : 0L);
                    if (prev != null || summaryById.size() < maxSummaryIndexPlans) {
                        summaryById.put(
                                planId,
                                TravelPlanSummaryResponse.fromDetails(scalarPlanSnapshot).withLocationCount(finalCount)
                        );
                        materializedSortedSummaries = null;
                    } else {
                        invalidateSummaryIndexLocked();
                    }
                }
            } finally {
                listLock.unlock();
            }
        });
    }

    /**
     * Zero-SQL write-through update when a Location is appended ({@code POST /api/travel-plans/{id}/locations}).
     */
    public void appendLocationAfterCommit(UUID planId, LocationResponse addedLocation) {
        if (!enabled || planId == null || addedLocation == null) {
            return;
        }

        runAfterCommitOrNow(() -> {
            detailLock.lock();
            try {
                long commitStamp = detailMutationSequence.incrementAndGet();
                recentInvalidationStamps.put(planId, commitStamp);
                StampedDetailsEntry current = detailLru.get(planId);
                if (current != null) {
                    List<LocationResponse> nextLocations = new ArrayList<>(current.payload().locations().size() + 1);
                    for (LocationResponse loc : current.payload().locations()) {
                        if (!Objects.equals(loc.id(), addedLocation.id())) {
                            nextLocations.add(loc);
                        }
                    }
                    nextLocations.add(addedLocation);
                    nextLocations.sort(LOCATION_ORDER_COMPARATOR);

                    detailLru.put(planId, new StampedDetailsEntry(
                            withLocations(current.payload(), List.copyOf(nextLocations)),
                            commitStamp,
                            System.nanoTime() + ttlNanos
                    ));
                    writeThroughRefreshes.incrementAndGet();
                }
            } finally {
                detailLock.unlock();
            }

            adjustSummaryLocationCount(planId, 1L);
        });
    }

    /**
     * Zero-SQL write-through update when a Location is edited ({@code PUT /api/locations/{id}} with version bump).
     */
    public void replaceLocationAfterCommit(UUID planId, LocationResponse updatedLocation) {
        if (!enabled || planId == null || updatedLocation == null) {
            return;
        }

        runAfterCommitOrNow(() -> {
            detailLock.lock();
            try {
                long commitStamp = detailMutationSequence.incrementAndGet();
                recentInvalidationStamps.put(planId, commitStamp);
                StampedDetailsEntry current = detailLru.get(planId);
                if (current != null) {
                    List<LocationResponse> existingLocs = current.payload().locations();
                    List<LocationResponse> nextLocs = new ArrayList<>(existingLocs.size());
                    boolean found = false;

                    for (LocationResponse loc : existingLocs) {
                        if (Objects.equals(loc.id(), updatedLocation.id())) {
                            found = true;
                            nextLocs.add(updatedLocation.version() >= loc.version() ? updatedLocation : loc);
                        } else {
                            nextLocs.add(loc);
                        }
                    }

                    if (found) {
                        detailLru.put(planId, new StampedDetailsEntry(
                                withLocations(current.payload(), List.copyOf(nextLocs)),
                                commitStamp,
                                System.nanoTime() + ttlNanos
                        ));
                        writeThroughRefreshes.incrementAndGet();
                    } else {
                        detailLru.remove(planId);
                        evictionsAndInvalidations.incrementAndGet();
                    }
                }
            } finally {
                detailLock.unlock();
            }
        });
    }

    /**
     * Zero-SQL write-through update when a Location is deleted ({@code DELETE /api/locations/{id}}).
     */
    public void removeLocationAfterCommit(UUID planId, UUID deletedLocationId) {
        if (!enabled || planId == null || deletedLocationId == null) {
            return;
        }

        runAfterCommitOrNow(() -> {
            detailLock.lock();
            try {
                long commitStamp = detailMutationSequence.incrementAndGet();
                recentInvalidationStamps.put(planId, commitStamp);
                StampedDetailsEntry current = detailLru.get(planId);
                if (current != null) {
                    List<LocationResponse> nextLocs = current.payload().locations().stream()
                            .filter(loc -> !Objects.equals(loc.id(), deletedLocationId))
                            .toList();
                    detailLru.put(planId, new StampedDetailsEntry(
                            withLocations(current.payload(), nextLocs),
                            commitStamp,
                            System.nanoTime() + ttlNanos
                    ));
                    writeThroughRefreshes.incrementAndGet();
                }
            } finally {
                detailLock.unlock();
            }

            adjustSummaryLocationCount(planId, -1L);
        });
    }

    /**
     * Evicts a deleted plan from both the detail LRU and the write-through summary index after commit.
     */
    public void evictPlanAfterCommit(UUID planId) {
        if (!enabled || planId == null) {
            return;
        }

        runAfterCommitOrNow(() -> {
            detailLock.lock();
            try {
                long stamp = detailMutationSequence.incrementAndGet();
                recentInvalidationStamps.put(planId, stamp);
                if (detailLru.remove(planId) != null) {
                    evictionsAndInvalidations.incrementAndGet();
                }
            } finally {
                detailLock.unlock();
            }

            listLock.lock();
            try {
                listMutationGeneration.incrementAndGet();
                fallbackPageLru.clear();
                if (summaryIndexReady && summaryById.remove(planId) != null) {
                    materializedSortedSummaries = null;
                }
            } finally {
                listLock.unlock();
            }
        });
    }

    public CacheStats snapshotStats() {
        int currentDetails;
        detailLock.lock();
        try {
            currentDetails = detailLru.size();
        } finally {
            detailLock.unlock();
        }

        int currentSummaries;
        listLock.lock();
        try {
            currentSummaries = summaryIndexReady ? summaryById.size() : fallbackPageLru.size();
        } finally {
            listLock.unlock();
        }

        return new CacheStats(
                enabled,
                maxDetailEntries,
                maxListEntries,
                currentDetails,
                currentSummaries,
                detailHits.get(),
                detailMisses.get(),
                listHits.get(),
                listMisses.get(),
                writeThroughRefreshes.get(),
                evictionsAndInvalidations.get()
        );
    }

    public void clearAll() {
        detailLock.lock();
        try {
            detailMutationSequence.incrementAndGet();
            detailLru.clear();
            recentInvalidationStamps.clear();
        } finally {
            detailLock.unlock();
        }

        listLock.lock();
        try {
            invalidateSummaryIndexLocked();
            fallbackPageLru.clear();
        } finally {
            listLock.unlock();
        }
    }

    private void upsertSummaryEntry(TravelPlanSummaryResponse summary) {
        listLock.lock();
        try {
            listMutationGeneration.incrementAndGet();
            fallbackPageLru.clear();
            if (summaryIndexReady) {
                if (summaryById.containsKey(summary.id()) || summaryById.size() < maxSummaryIndexPlans) {
                    TravelPlanSummaryResponse prev = summaryById.get(summary.id());
                    if (prev == null || summary.version() >= prev.version()) {
                        summaryById.put(summary.id(), summary);
                        materializedSortedSummaries = null;
                    }
                } else {
                    invalidateSummaryIndexLocked();
                }
            }
        } finally {
            listLock.unlock();
        }
    }

    private void adjustSummaryLocationCount(UUID planId, long delta) {
        listLock.lock();
        try {
            listMutationGeneration.incrementAndGet();
            fallbackPageLru.clear();
            if (summaryIndexReady) {
                TravelPlanSummaryResponse existing = summaryById.get(planId);
                if (existing != null) {
                    summaryById.put(planId, existing.withLocationCount(existing.locationCount() + delta));
                    materializedSortedSummaries = null;
                } else {
                    invalidateSummaryIndexLocked();
                }
            }
        } finally {
            listLock.unlock();
        }
    }

    private void invalidateSummaryIndexLocked() {
        listMutationGeneration.incrementAndGet();
        summaryIndexReady = false;
        summaryById.clear();
        materializedSortedSummaries = null;
    }

    private List<TravelPlanSummaryResponse> sliceSummariesLocked(Integer page, Integer size) {
        if (materializedSortedSummaries == null) {
            List<TravelPlanSummaryResponse> sorted = new ArrayList<>(summaryById.values());
            sorted.sort(SUMMARY_ORDER_COMPARATOR);
            materializedSortedSummaries = List.copyOf(sorted);
        }
        return sliceFromList(materializedSortedSummaries, page, size);
    }

    private static List<TravelPlanSummaryResponse> sliceFromList(
            List<TravelPlanSummaryResponse> all,
            Integer page,
            Integer size
    ) {
        if (page == null || size == null) {
            return all;
        }
        int fromIdx = page * size;
        if (fromIdx >= all.size()) {
            return List.of();
        }
        int toIdx = Math.min(all.size(), fromIdx + size);
        return all.subList(fromIdx, toIdx);
    }

    private static void runAfterCommitOrNow(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private static TravelPlanDetailsResponse freezeDetails(TravelPlanDetailsResponse dto) {
        Objects.requireNonNull(dto, "TravelPlanDetailsResponse must not be null");
        List<LocationResponse> safeLocations = dto.locations() == null
                ? List.of()
                : List.copyOf(dto.locations());
        return withLocations(dto, safeLocations);
    }

    private static TravelPlanDetailsResponse withLocations(
            TravelPlanDetailsResponse base,
            List<LocationResponse> locations
    ) {
        return TravelPlanDetailsResponse.builder()
                .id(base.id())
                .title(base.title())
                .description(base.description())
                .startDate(base.startDate())
                .endDate(base.endDate())
                .budget(base.budget())
                .currency(base.currency())
                .isPublic(base.isPublic())
                .version(base.version())
                .createdAt(base.createdAt())
                .updatedAt(base.updatedAt())
                .locations(locations)
                .build();
    }

    private static <T> T unwrapFuture(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException ex) {
            throw propagate(ex.getCause() != null ? ex.getCause() : ex);
        }
    }

    private static RuntimeException propagate(Throwable ex) {
        if (ex instanceof RuntimeException re) {
            return re;
        }
        if (ex instanceof Error err) {
            throw err;
        }
        return new IllegalStateException(ex);
    }

    private record ListPageKey(Integer page, Integer size) {
    }

    private record StampedDetailsEntry(
            TravelPlanDetailsResponse payload,
            long mutationStamp,
            long expiresAtNanos
    ) {
    }

    private record StampedListEntry(
            List<TravelPlanSummaryResponse> payload,
            long generation,
            long expiresAtNanos
    ) {
    }

    public record CacheStats(
            boolean enabled,
            int maxDetailEntries,
            int maxListEntries,
            int detailEntries,
            int listEntries,
            long detailHits,
            long detailMisses,
            long listHits,
            long listMisses,
            long writeThroughRefreshes,
            long evictionsAndInvalidations
    ) {
        public double detailHitRatio() {
            long total = detailHits + detailMisses;
            return total == 0 ? 0.0 : (double) detailHits / total;
        }

        public double listHitRatio() {
            long total = listHits + listMisses;
            return total == 0 ? 0.0 : (double) listHits / total;
        }
    }
}
