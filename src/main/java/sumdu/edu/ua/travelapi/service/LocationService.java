package sumdu.edu.ua.travelapi.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.OptimisticLockException;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import sumdu.edu.ua.travelapi.cache.TravelPlanReadCache;
import sumdu.edu.ua.travelapi.dto.CreateLocationRequest;
import sumdu.edu.ua.travelapi.dto.LocationResponse;
import sumdu.edu.ua.travelapi.dto.UpdateLocationRequest;
import sumdu.edu.ua.travelapi.entity.Location;
import sumdu.edu.ua.travelapi.entity.TravelPlan;
import sumdu.edu.ua.travelapi.exception.OptimisticLockConflictException;
import sumdu.edu.ua.travelapi.exception.ResourceNotFoundException;
import sumdu.edu.ua.travelapi.exception.ValidationException;
import sumdu.edu.ua.travelapi.repository.LocationRepository;
import sumdu.edu.ua.travelapi.repository.TravelPlanRepository;
import sumdu.edu.ua.travelapi.security.XssSanitizer;
import sumdu.edu.ua.travelapi.sharding.ShardExecutionRouter;
import sumdu.edu.ua.travelapi.sharding.ShardRoutingContext;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class LocationService {

    private final LocationRepository locationRepo;
    private final TravelPlanRepository planRepo;
    private final PlatformTransactionManager txManager;
    private final EntityManager entityManager;
    private final XssSanitizer sanitizer;
    private final TravelPlanReadCache readCache;
    private final ShardExecutionRouter shardRouter;

    public LocationResponse appendStop(UUID planId, CreateLocationRequest payload) {
        String safeName = cleanRequiredLabel(payload.name());
        String safeAddr = sanitizer.sanitize(payload.address());
        String safeNotes = sanitizer.sanitize(payload.notes());

        String planShardKey = ShardRoutingContext.shardKeyForUuid(planId);
        // Generate location UUID sharing the travel plan's last hex character so direct location
        // endpoints (/api/locations/{id}) deterministically route to the exact same shard database
        UUID locationId = ShardRoutingContext.generateUuidWithShardSuffix(planShardKey);

        return shardRouter.executeOnShard(planShardKey, () -> {
            TransactionTemplate isolatedTx = new TransactionTemplate(txManager);
            isolatedTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

            DataIntegrityViolationException lastViolation = null;
            for (int tryIdx = 0; tryIdx < 3; tryIdx++) {
                try {
                    LocationResponse stored = isolatedTx.execute(txStatus -> {
                        TravelPlan parent = planRepo.findByIdForUpdate(planId)
                                .orElseThrow(() -> new ResourceNotFoundException("Travel plan not found"));
                        int nextSlot = locationRepo.findMaxVisitOrderByTravelPlanId(planId) + 1;

                        Location entity = Location.builder()
                                .id(locationId)
                                .travelPlan(parent)
                                .name(safeName)
                                .address(safeAddr)
                                .latitude(payload.latitude())
                                .longitude(payload.longitude())
                                .visitOrder(nextSlot)
                                .arrivalDate(payload.arrivalDate())
                                .departureDate(payload.departureDate())
                                .budget(payload.budget())
                                .notes(safeNotes)
                                .build();

                        Location saved = locationRepo.saveAndFlush(entity);
                        LocationResponse response = LocationResponse.from(saved);
                        readCache.appendLocationAfterCommit(planId, response);
                        return response;
                    });
                    if (stored != null) {
                        return stored;
                    }
                } catch (DataIntegrityViolationException ex) {
                    lastViolation = ex;
                }
            }
            throw lastViolation != null ? lastViolation : new IllegalStateException("Order allocation failed");
        });
    }

    public LocationResponse editStop(UUID stopId, UpdateLocationRequest patch) {
        String resolvedShard = resolveLocationShard(stopId);

        return shardRouter.executeOnShard(resolvedShard, () -> {
            TransactionTemplate updateTx = new TransactionTemplate(txManager);
            try {
                return updateTx.execute(txStatus -> {
                    Location target = locationRepo.findById(stopId)
                            .orElseThrow(() -> new ResourceNotFoundException("Location not found"));

                    if (!Objects.equals(target.getVersion(), patch.version())) {
                        throw new OptimisticLockConflictException("Location", target.getVersion());
                    }

                    boolean mutated = false;
                    if (patch.name() != null) {
                        String nextName = cleanRequiredLabel(patch.name());
                        mutated |= !Objects.equals(target.getName(), nextName);
                        target.setName(nextName);
                    }
                    if (patch.address() != null) {
                        String nextAddr = sanitizer.sanitize(patch.address());
                        mutated |= !Objects.equals(target.getAddress(), nextAddr);
                        target.setAddress(nextAddr);
                    }
                    if (patch.latitude() != null) {
                        mutated |= !sameDecimal(target.getLatitude(), patch.latitude());
                        target.setLatitude(patch.latitude());
                    }
                    if (patch.longitude() != null) {
                        mutated |= !sameDecimal(target.getLongitude(), patch.longitude());
                        target.setLongitude(patch.longitude());
                    }
                    if (patch.budget() != null) {
                        mutated |= !sameDecimal(target.getBudget(), patch.budget());
                        target.setBudget(patch.budget());
                    }
                    if (patch.notes() != null) {
                        String nextNotes = sanitizer.sanitize(patch.notes());
                        mutated |= !Objects.equals(target.getNotes(), nextNotes);
                        target.setNotes(nextNotes);
                    }

                    OffsetDateTime effStart = patch.arrivalDate() != null ? patch.arrivalDate() : target.getArrivalDate();
                    OffsetDateTime effEnd = patch.departureDate() != null ? patch.departureDate() : target.getDepartureDate();
                    if (effStart != null && effEnd != null && effEnd.isBefore(effStart)) {
                        throw new ValidationException("Departure date must be on or after arrival date");
                    }
                    mutated |= !Objects.equals(target.getArrivalDate(), effStart);
                    mutated |= !Objects.equals(target.getDepartureDate(), effEnd);
                    target.setArrivalDate(effStart);
                    target.setDepartureDate(effEnd);

                    if (!mutated) {
                        entityManager.lock(target, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
                    }

                    Location saved = locationRepo.saveAndFlush(target);
                    LocationResponse response = LocationResponse.from(saved);
                    readCache.replaceLocationAfterCommit(response.travelPlanId(), response);
                    return response;
                });
            } catch (ObjectOptimisticLockingFailureException | OptimisticLockException ex) {
                Integer currentVer = locationRepo.findVersionById(stopId)
                        .orElseThrow(() -> new ResourceNotFoundException("Location not found"));
                throw new OptimisticLockConflictException("Location", currentVer);
            }
        });
    }

    public void removeStop(UUID stopId) {
        String resolvedShard = resolveLocationShard(stopId);

        shardRouter.executeOnShard(resolvedShard, () -> {
            TransactionTemplate deleteTx = new TransactionTemplate(txManager);
            deleteTx.executeWithoutResult(txStatus -> {
                Location target = locationRepo.findById(stopId)
                        .orElseThrow(() -> new ResourceNotFoundException("Location not found"));
                UUID parentPlanId = target.getTravelPlan().getId();
                locationRepo.delete(target);
                readCache.removeLocationAfterCommit(parentPlanId, stopId);
            });
            return null;
        });
    }

    private String resolveLocationShard(UUID stopId) {
        String preferredShard = ShardRoutingContext.shardKeyForUuid(stopId);
        if (!shardRouter.isShardingEnabled()) {
            return preferredShard;
        }

        TransactionTemplate readTx = new TransactionTemplate(txManager);
        readTx.setReadOnly(true);

        Optional<ShardExecutionRouter.ShardMatch<Integer>> match = shardRouter.findFirstAcrossShards(
                preferredShard,
                shardKey -> readTx.execute(status -> locationRepo.findVersionById(stopId))
        );
        return match.map(ShardExecutionRouter.ShardMatch::shardKey).orElse(preferredShard);
    }

    private boolean sameDecimal(BigDecimal left, BigDecimal right) {
        if (left == right) {
            return true;
        }
        return left != null && right != null && left.compareTo(right) == 0;
    }

    private String cleanRequiredLabel(String raw) {
        String cleaned = sanitizer.sanitize(raw);
        if (cleaned == null || cleaned.isBlank()) {
            throw new ValidationException("Location name is required");
        }
        if (cleaned.length() > 200) {
            throw new ValidationException("Location name exceeds 200 chars");
        }
        return cleaned;
    }
}
