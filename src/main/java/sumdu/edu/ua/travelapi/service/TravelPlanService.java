package sumdu.edu.ua.travelapi.service;

import jakarta.persistence.OptimisticLockException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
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

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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

    private final TravelPlanRepository travelPlanRepository;
    private final TransactionTemplate transactionTemplate;
    private final XssSanitizer xssSanitizer;

    @Transactional(readOnly = true)
    public List<TravelPlanSummaryResponse> listTravelPlans(Integer page, Integer size) {
        List<TravelPlanSummaryProjection> projections;
        if (page != null || size != null) {
            int resolvedPage = page != null ? page : 0;
            int resolvedSize = size != null ? size : DEFAULT_PAGE_SIZE;
            if (resolvedPage < 0) {
                throw new ValidationException("Page index must be non-negative");
            }
            if (resolvedSize < 1 || resolvedSize > MAX_PAGE_SIZE) {
                throw new ValidationException("Page size must be between 1 and " + MAX_PAGE_SIZE);
            }
            projections = travelPlanRepository.findAllWithLocationCount(PageRequest.of(resolvedPage, resolvedSize));
        } else {
            projections = travelPlanRepository.findAllWithLocationCount();
        }

        return projections.stream()
                .map(p -> TravelPlanSummaryResponse.from(p.getTravelPlan(), p.getLocationCount()))
                .toList();
    }

    @Transactional
    public TravelPlanResponse createTravelPlan(CreateTravelPlanRequest request) {
        String sanitizedTitle = sanitizeRequiredTitle(request.title());
        String sanitizedDescription = xssSanitizer.sanitize(request.description());

        TravelPlan plan = TravelPlan.builder()
                .title(sanitizedTitle)
                .description(sanitizedDescription)
                .startDate(request.startDate())
                .endDate(request.endDate())
                .budget(request.budget())
                .currency(request.currency() != null ? request.currency() : DEFAULT_CURRENCY)
                .isPublic(request.isPublic() != null ? request.isPublic() : false)
                .version(1)
                .build();

        TravelPlan saved = travelPlanRepository.saveAndFlush(plan);
        return TravelPlanResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public TravelPlanDetailsResponse getTravelPlanById(UUID id) {
        TravelPlan plan = travelPlanRepository.findByIdWithLocations(id)
                .orElseThrow(() -> new ResourceNotFoundException(PLAN_NOT_FOUND_MESSAGE));
        return TravelPlanDetailsResponse.from(plan);
    }

    public TravelPlanResponse updateTravelPlan(UUID id, UpdateTravelPlanRequest request) {
        String sanitizedTitle = sanitizeRequiredTitle(request.title());
        String sanitizedDescription = xssSanitizer.sanitize(request.description());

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
                return TravelPlanResponse.from(saved);
            });
        } catch (ObjectOptimisticLockingFailureException | OptimisticLockException ex) {
            Integer currentVersion = travelPlanRepository.findVersionById(id)
                    .orElseThrow(() -> new ResourceNotFoundException(PLAN_NOT_FOUND_MESSAGE));
            throw new OptimisticLockConflictException(currentVersion);
        }
    }

    @Transactional
    public void deleteTravelPlan(UUID id) {
        TravelPlan plan = travelPlanRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException(PLAN_NOT_FOUND_MESSAGE));
        travelPlanRepository.delete(plan);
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
