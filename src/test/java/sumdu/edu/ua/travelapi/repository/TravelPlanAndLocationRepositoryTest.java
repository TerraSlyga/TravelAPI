package sumdu.edu.ua.travelapi.repository;

import jakarta.persistence.EntityManager;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import sumdu.edu.ua.travelapi.entity.Location;
import sumdu.edu.ua.travelapi.entity.TravelPlan;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
class TravelPlanAndLocationRepositoryTest {

    private static ValidatorFactory validatorFactory;
    private static Validator validator;

    @Autowired
    private TravelPlanRepository travelPlanRepository;

    @Autowired
    private LocationRepository locationRepository;

    @Autowired
    private EntityManager entityManager;

    @BeforeAll
    static void initValidator() {
        validatorFactory = Validation.buildDefaultValidatorFactory();
        validator = validatorFactory.getValidator();
    }

    @AfterAll
    static void closeValidator() {
        validatorFactory.close();
    }

    @Test
    void shouldPersistTravelPlanWithDefaultsAndStartVersionAtOne() {
        TravelPlan plan = TravelPlan.builder()
                .title("European Journey")
                .description("Summer trip")
                .startDate(LocalDate.of(2025, 6, 1))
                .endDate(LocalDate.of(2025, 6, 15))
                .budget(new BigDecimal("2500.00"))
                .build();

        TravelPlan saved = travelPlanRepository.saveAndFlush(plan);

        assertThat(saved.getId()).isNotNull();
        assertThat(saved.getCurrency()).isEqualTo("USD");
        assertThat(saved.getIsPublic()).isFalse();
        assertThat(saved.getVersion()).isEqualTo(1);
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(saved.getUpdatedAt()).isNotNull();
    }

    @Test
    void shouldIncrementVersionOnUpdateAndDetectOptimisticLockConflict() {
        TravelPlan saved = travelPlanRepository.saveAndFlush(
                TravelPlan.builder().title("Initial Plan").build()
        );
        assertThat(saved.getVersion()).isEqualTo(1);

        saved.setTitle("Updated Plan");
        TravelPlan updated = travelPlanRepository.saveAndFlush(saved);
        assertThat(updated.getVersion()).isEqualTo(2);

        entityManager.detach(updated);
        TravelPlan stale = TravelPlan.builder()
                .id(updated.getId())
                .title("Stale Update")
                .currency("USD")
                .isPublic(false)
                .version(1)
                .createdAt(updated.getCreatedAt())
                .updatedAt(updated.getUpdatedAt())
                .build();

        assertThatThrownBy(() -> travelPlanRepository.saveAndFlush(stale))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
    }

    @Test
    void shouldPersistOrderedLocationsAndCascadeDeleteWithPlan() {
        TravelPlan plan = travelPlanRepository.saveAndFlush(
                TravelPlan.builder().title("Paris Trip").build()
        );

        Location first = Location.builder()
                .travelPlan(plan)
                .name("Eiffel Tower")
                .latitude(new BigDecimal("48.858844"))
                .longitude(new BigDecimal("2.294351"))
                .visitOrder(1)
                .arrivalDate(OffsetDateTime.of(2025, 6, 2, 9, 0, 0, 0, ZoneOffset.UTC))
                .departureDate(OffsetDateTime.of(2025, 6, 2, 12, 0, 0, 0, ZoneOffset.UTC))
                .budget(new BigDecimal("25.00"))
                .build();

        Location second = Location.builder()
                .travelPlan(plan)
                .name("Louvre Museum")
                .visitOrder(2)
                .budget(new BigDecimal("15.00"))
                .build();

        locationRepository.saveAllAndFlush(List.of(second, first));
        entityManager.clear();

        List<Location> ordered = locationRepository.findByTravelPlanIdOrderByVisitOrderAsc(plan.getId());
        assertThat(ordered).extracting(Location::getName)
                .containsExactly("Eiffel Tower", "Louvre Museum");
        assertThat(locationRepository.findMaxVisitOrderByTravelPlanId(plan.getId())).isEqualTo(2);

        TravelPlan loaded = travelPlanRepository.findByIdWithLocations(plan.getId()).orElseThrow();
        assertThat(loaded.getLocations()).hasSize(2);

        travelPlanRepository.delete(loaded);
        travelPlanRepository.flush();

        assertThat(locationRepository.countByTravelPlanId(plan.getId())).isZero();
    }

    @Test
    void shouldEnforceUniquePlanOrderConstraint() {
        TravelPlan plan = travelPlanRepository.saveAndFlush(
                TravelPlan.builder().title("Duplicate Order Test").build()
        );

        locationRepository.saveAndFlush(Location.builder()
                .travelPlan(plan)
                .name("Stop 1")
                .visitOrder(1)
                .build());

        Location duplicateOrder = Location.builder()
                .travelPlan(plan)
                .name("Stop 1 Duplicate")
                .visitOrder(1)
                .build();

        assertThatThrownBy(() -> locationRepository.saveAndFlush(duplicateOrder))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void shouldValidateTravelPlanAndLocationConstraints() {
        TravelPlan invalidPlan = TravelPlan.builder()
                .title("   ")
                .startDate(LocalDate.of(2025, 6, 15))
                .endDate(LocalDate.of(2025, 6, 1))
                .budget(new BigDecimal("-10.123"))
                .currency("usd")
                .build();

        Set<ConstraintViolation<TravelPlan>> planViolations = validator.validate(invalidPlan);
        assertThat(planViolations).hasSizeGreaterThanOrEqualTo(5);

        Location invalidLocation = Location.builder()
                .name("")
                .latitude(new BigDecimal("91.000000"))
                .longitude(new BigDecimal("-181.000000"))
                .visitOrder(0)
                .arrivalDate(OffsetDateTime.of(2025, 6, 2, 15, 0, 0, 0, ZoneOffset.UTC))
                .departureDate(OffsetDateTime.of(2025, 6, 2, 9, 0, 0, 0, ZoneOffset.UTC))
                .budget(new BigDecimal("-1.00"))
                .build();

        Set<ConstraintViolation<Location>> locationViolations = validator.validate(invalidLocation);
        assertThat(locationViolations).hasSizeGreaterThanOrEqualTo(7);
    }
}
