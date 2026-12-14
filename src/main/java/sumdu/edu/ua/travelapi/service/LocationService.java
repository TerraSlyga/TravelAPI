package sumdu.edu.ua.travelapi.service;

import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import sumdu.edu.ua.travelapi.dto.CreateLocationRequest;
import sumdu.edu.ua.travelapi.dto.LocationResponse;
import sumdu.edu.ua.travelapi.dto.UpdateLocationRequest;
import sumdu.edu.ua.travelapi.entity.Location;
import sumdu.edu.ua.travelapi.entity.TravelPlan;
import sumdu.edu.ua.travelapi.exception.ResourceNotFoundException;
import sumdu.edu.ua.travelapi.exception.ValidationException;
import sumdu.edu.ua.travelapi.repository.LocationRepository;
import sumdu.edu.ua.travelapi.repository.TravelPlanRepository;
import sumdu.edu.ua.travelapi.security.XssSanitizer;

import java.time.OffsetDateTime;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class LocationService {

    private final LocationRepository locationRepo;
    private final TravelPlanRepository planRepo;
    private final PlatformTransactionManager txManager;
    private final XssSanitizer sanitizer;

    public LocationResponse appendStop(UUID planId, CreateLocationRequest payload) {
        String safeName = cleanRequiredLabel(payload.name());
        String safeAddr = sanitizer.sanitize(payload.address());
        String safeNotes = sanitizer.sanitize(payload.notes());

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
                    return LocationResponse.from(locationRepo.saveAndFlush(entity));
                });
                if (stored != null) {
                    return stored;
                }
            } catch (DataIntegrityViolationException ex) {
                lastViolation = ex;
            }
        }
        throw lastViolation != null ? lastViolation : new IllegalStateException("Order allocation failed");
    }

    @Transactional
    public LocationResponse editStop(UUID stopId, UpdateLocationRequest patch) {
        Location target = locationRepo.findById(stopId)
                .orElseThrow(() -> new ResourceNotFoundException("Location not found"));

        if (patch.name() != null) {
            target.setName(cleanRequiredLabel(patch.name()));
        }
        if (patch.address() != null) {
            target.setAddress(sanitizer.sanitize(patch.address()));
        }
        if (patch.latitude() != null) {
            target.setLatitude(patch.latitude());
        }
        if (patch.longitude() != null) {
            target.setLongitude(patch.longitude());
        }
        if (patch.budget() != null) {
            target.setBudget(patch.budget());
        }
        if (patch.notes() != null) {
            target.setNotes(sanitizer.sanitize(patch.notes()));
        }

        OffsetDateTime effStart = patch.arrivalDate() != null ? patch.arrivalDate() : target.getArrivalDate();
        OffsetDateTime effEnd = patch.departureDate() != null ? patch.departureDate() : target.getDepartureDate();
        if (effStart != null && effEnd != null && effEnd.isBefore(effStart)) {
            throw new ValidationException("Departure date must be on or after arrival date");
        }
        target.setArrivalDate(effStart);
        target.setDepartureDate(effEnd);

        return LocationResponse.from(locationRepo.saveAndFlush(target));
    }

    @Transactional
    public void removeStop(UUID stopId) {
        Location target = locationRepo.findById(stopId)
                .orElseThrow(() -> new ResourceNotFoundException("Location not found"));
        locationRepo.delete(target);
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
