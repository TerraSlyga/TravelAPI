package sumdu.edu.ua.travelapi.service;

import jakarta.persistence.OptimisticLockException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import sumdu.edu.ua.travelapi.cache.TravelPlanReadCache;
import sumdu.edu.ua.travelapi.dto.CreateTravelPlanRequest;
import sumdu.edu.ua.travelapi.dto.TravelPlanDetailsResponse;
import sumdu.edu.ua.travelapi.dto.TravelPlanResponse;
import sumdu.edu.ua.travelapi.dto.TravelPlanSummaryResponse;
import sumdu.edu.ua.travelapi.dto.UpdateTravelPlanRequest;
import sumdu.edu.ua.travelapi.entity.TravelPlan;
import sumdu.edu.ua.travelapi.exception.OptimisticLockConflictException;
import sumdu.edu.ua.travelapi.exception.ResourceNotFoundException;
import sumdu.edu.ua.travelapi.exception.ValidationException;
import sumdu.edu.ua.travelapi.repository.TravelPlanRepository;
import sumdu.edu.ua.travelapi.repository.TravelPlanSummaryProjection;
import sumdu.edu.ua.travelapi.security.XssSanitizer;
import sumdu.edu.ua.travelapi.sharding.ShardExecutionRouter;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TravelPlanService {

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final String DEFAULT_CURRENCY = "USD";
    private static final String PLAN_NOT_FOUND_MESSAGE = "Travel plan not found";

    private static final Comparator<TravelPlanSummaryResponse> SUMMARY_UPDATED_DESC =
            Comparator.comparing(
                    TravelPlanSummaryResponse::updatedAt,
                    Comparator.nullsLast(Comparator.reverseOrder())
            );

    private final TravelPlanRepository travelPlanRepository;
    private final TransactionTemplate transactionTemplate;
    private final PlatformTransactionManager transactionManager;
    private final XssSanitizer xssSanitizer;
    private final TravelPlanReadCache readCache;
    private final ShardExecutionRouter shardRouter;

    private TransactionTemplate readOnlyTxTemplate() {
        TransactionTemplate readTx = new TransactionTemplate(transactionManager);
        readTx.setReadOnly(true);
        return readTx;
    }

    public List<TravelPlanSummaryResponse> listTravelPlans(Integer page, Integer size) {
        Integer resolvedPage = null;
        Integer resolvedSize = null;

        if (page != null || size != null) {
            resolvedPage = page != null ? page : 0;
            resolvedSize = size != null ? size : DEFAULT_PAGE_SIZE;
            if (resolvedPage < 0) {
                throw new ValidationException("Page index must be non-negative");
            }
            if (resolvedSize < 1 || resolvedSize > MAX_PAGE_SIZE) {
                throw new ValidationException("Page size must be between 1 and " + MAX_PAGE_SIZE);
            }
        }

        final Integer cachePage = resolvedPage;
        final Integer cacheSize = resolvedSize;

        return readCache.getOrLoadPlanList(
                cachePage,
                cacheSize,
                this::loadAllSummariesAcrossShards,
                () -> loadPagedSummariesAcrossShards(cachePage, cacheSize)
        );
    }

    public TravelPlanResponse createTravelPlan(CreateTravelPlanRequest request) {
        String sanitizedTitle = sanitizeRequiredTitle(request.title());
        String sanitizedDescription = xssSanitizer.sanitize(request.description());

        // Generate UUID before saving so shard routing selects the target pool from its last hex character
        UUID generatedId = UUID.randomUUID();

        return shardRouter.executeOnUuid(generatedId, () -> transactionTemplate.execute(status -> {
            TravelPlan plan = TravelPlan.builder()
                    .id(generatedId)
                    .title(sanitizedTitle)
                    .description(sanitizedDescription)
                    .startDate(request.startDate())
                    .endDate(request.endDate())
                    .budget(request.budget())
                    .currency(request.currency() != null ? request.currency() : DEFAULT_CURRENCY)
                    .isPublic(request.isPublic() != null ? request.isPublic() : false)
                    .build();

            TravelPlan saved = travelPlanRepository.saveAndFlush(plan);
            readCache.refreshPlanAfterCommit(saved.getId(), TravelPlanDetailsResponse.from(saved));
            return TravelPlanResponse.from(saved);
        }));
    }

    public TravelPlanDetailsResponse getTravelPlanById(UUID id) {
        return readCache.getOrLoadPlanDetails(
                id,
                () -> shardRouter.executeOnUuid(id, () -> readOnlyTxTemplate().execute(status -> {
                    TravelPlan plan = travelPlanRepository.findByIdWithLocations(id)
                            .orElseThrow(() -> new ResourceNotFoundException(PLAN_NOT_FOUND_MESSAGE));
                    return TravelPlanDetailsResponse.from(plan);
                }))
        );
    }

    public TravelPlanResponse updateTravelPlan(UUID id, UpdateTravelPlanRequest request) {
        String sanitizedTitle = sanitizeRequiredTitle(request.title());
        String sanitizedDescription = xssSanitizer.sanitize(request.description());

        return shardRouter.executeOnUuid(id, () -> {
            try {
                return transactionTemplate.execute(status -> {
                    TravelPlan plan = travelPlanRepository.findById(id)
                            .orElseThrow(() -> new ResourceNotFoundException(PLAN_NOT_FOUND_MESSAGE));

                    if (!Objects.equals(plan.getVersion(), request.version())) {
                        throw new OptimisticLockConflictException(plan.getVersion());
                    }

                    LocalDate newStartDate = request.startDate() != null ? request.startDate() : plan.getStartDate();
                    LocalDate newEndDate = request.endDate() != null ? request.endDate() : plan.getEndDate();
                    if (newStartDate != null && newEndDate != null && newEndDate.isBefore(newStartDate)) {
                        throw new ValidationException("End date must be on or after start date");
                    }

                    plan.setTitle(sanitizedTitle);
                    if (request.description() != null) {
                        plan.setDescription(sanitizedDescription);
                    }
                    plan.setStartDate(newStartDate);
                    plan.setEndDate(newEndDate);
                    if (request.budget() != null) {
                        plan.setBudget(request.budget());
                    }
                    if (request.currency() != null) {
                        plan.setCurrency(request.currency());
                    }
                    if (request.isPublic() != null) {
                        plan.setIsPublic(request.isPublic());
                    }

                    OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
                    if (plan.getUpdatedAt() != null && !now.isAfter(plan.getUpdatedAt())) {
                        now = plan.getUpdatedAt().plusNanos(1_000L);
                    }
                    plan.setUpdatedAt(now);

                    TravelPlan saved = travelPlanRepository.saveAndFlush(plan);

                    // Zero-join write-through refresh on PUT version bump
                    readCache.refreshPlanMetadataAfterCommit(scalarSnapshot(saved));

                    return TravelPlanResponse.from(saved);
                });
            } catch (ObjectOptimisticLockingFailureException | OptimisticLockException ex) {
                Integer currentVersion = travelPlanRepository.findVersionById(id)
                        .orElseThrow(() -> new ResourceNotFoundException(PLAN_NOT_FOUND_MESSAGE));
                throw new OptimisticLockConflictException(currentVersion);
            }
        });
    }

    public void deleteTravelPlan(UUID id) {
        shardRouter.runOnUuid(id, () -> transactionTemplate.executeWithoutResult(status -> {
            TravelPlan plan = travelPlanRepository.findById(id)
                    .orElseThrow(() -> new ResourceNotFoundException(PLAN_NOT_FOUND_MESSAGE));
            travelPlanRepository.delete(plan);
            readCache.evictPlanAfterCommit(id);
        }));
    }

    private List<TravelPlanSummaryResponse> loadAllSummariesAcrossShards() {
        if (!shardRouter.isShardingEnabled()) {
            return readOnlyTxTemplate().execute(
                    status -> mapProjections(travelPlanRepository.findAllWithLocationCount())
            );
        }

        List<TravelPlanSummaryResponse> combined = shardRouter.fanOutFlat(shardKey ->
                readOnlyTxTemplate().execute(status -> mapProjections(travelPlanRepository.findAllWithLocationCount()))
        );
        combined.sort(SUMMARY_UPDATED_DESC);
        return List.copyOf(combined);
    }

    private List<TravelPlanSummaryResponse> loadPagedSummariesAcrossShards(int page, int size) {
        if (!shardRouter.isShardingEnabled()) {
            return readOnlyTxTemplate().execute(
                    status -> mapProjections(travelPlanRepository.findAllWithLocationCount(PageRequest.of(page, size)))
            );
        }

        long limitLong = (long) (page + 1) * size;
        int perShardLimit = limitLong > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) limitLong;

        List<TravelPlanSummaryResponse> combined = shardRouter.fanOutFlat(shardKey ->
                readOnlyTxTemplate().execute(status -> mapProjections(
                        travelPlanRepository.findAllWithLocationCount(PageRequest.of(0, perShardLimit))
                ))
        );
        combined.sort(SUMMARY_UPDATED_DESC);

        int fromIdx = page * size;
        if (fromIdx >= combined.size()) {
            return List.of();
        }
        int toIdx = Math.min(combined.size(), fromIdx + size);
        return List.copyOf(combined.subList(fromIdx, toIdx));
    }

    private static List<TravelPlanSummaryResponse> mapProjections(List<TravelPlanSummaryProjection> projections) {
        return projections.stream()
                .map(p -> TravelPlanSummaryResponse.from(p.getTravelPlan(), p.getLocationCount()))
                .toList();
    }

    private static TravelPlanDetailsResponse scalarSnapshot(TravelPlan plan) {
        return TravelPlanDetailsResponse.builder()
                .id(plan.getId())
                .title(plan.getTitle())
                .description(plan.getDescription())
                .startDate(plan.getStartDate())
                .endDate(plan.getEndDate())
                .budget(plan.getBudget())
                .currency(plan.getCurrency())
                .isPublic(plan.getIsPublic())
                .version(plan.getVersion())
                .createdAt(plan.getCreatedAt())
                .updatedAt(plan.getUpdatedAt())
                .locations(List.of())
                .build();
    }

    private String sanitizeRequiredTitle(String rawTitle) {
        String sanitized = xssSanitizer.sanitize(rawTitle);
        if (sanitized == null || sanitized.isBlank()) {
            throw new ValidationException("Title is required");
        }
        if (sanitized.length() > 200) {
            throw new ValidationException("Title must not exceed 200 characters");
        }
        return sanitized;
    }
}
