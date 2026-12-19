package sumdu.edu.ua.travelapi.entity;

import jakarta.persistence.CascadeType;
import jakarta.persistence.CheckConstraint;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.ColumnDefault;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(
        name = "travel_plans",
        indexes = {
                @Index(name = "idx_travel_plans_dates", columnList = "start_date, end_date"),
                @Index(name = "idx_travel_plans_public", columnList = "is_public, updated_at DESC"),
                @Index(name = "idx_travel_plans_updated", columnList = "updated_at DESC")
        },
        check = {
                @CheckConstraint(
                        name = "check_dates",
                        constraint = "end_date IS NULL OR start_date IS NULL OR end_date >= start_date"
                ),
                @CheckConstraint(
                        name = "check_budget",
                        constraint = "budget IS NULL OR budget >= 0"
                )
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = "locations")
public class TravelPlan implements Persistable<UUID> {

    @Id
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @NotBlank(message = "Title is required")
    @Size(max = 200, message = "Title must not exceed 200 characters")
    @Column(
            name = "title",
            nullable = false,
            length = 200,
            check = @CheckConstraint(name = "check_travel_plan_title", constraint = "LENGTH(TRIM(title)) > 0")
    )
    private String title;

    @Column(name = "description", columnDefinition = "TEXT")
    private String description;

    @Column(name = "start_date")
    private LocalDate startDate;

    @Column(name = "end_date")
    private LocalDate endDate;

    @DecimalMin(value = "0.00", message = "Budget must be non-negative")
    @Digits(integer = 8, fraction = 2, message = "Budget must have at most 8 integer digits and 2 decimal places")
    @Column(name = "budget", precision = 10, scale = 2)
    private BigDecimal budget;

    @NotNull(message = "Currency is required")
    @Pattern(regexp = "^[A-Z]{3}$", message = "Currency must be a valid 3-letter uppercase ISO 4217 code")
    @Column(
            name = "currency",
            nullable = false,
            length = 3,
            check = @CheckConstraint(name = "check_currency_length", constraint = "LENGTH(currency) = 3")
    )
    @ColumnDefault("'USD'")
    @Builder.Default
    private String currency = "USD";

    @NotNull(message = "Public flag is required")
    @Column(name = "is_public", nullable = false)
    @ColumnDefault("false")
    @Builder.Default
    private Boolean isPublic = false;

    @Version
    @Positive(message = "Version must be greater than 0")
    @Column(
            name = "version",
            nullable = false,
            check = @CheckConstraint(name = "check_version_positive", constraint = "version > 0")
    )
    @ColumnDefault("1")
    private Integer version;

    @Column(name = "created_at", nullable = false, updatable = false)
    @ColumnDefault("NOW()")
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    @ColumnDefault("NOW()")
    private OffsetDateTime updatedAt;

    @OneToMany(mappedBy = "travelPlan", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("visitOrder ASC")
    @Builder.Default
    private List<Location> locations = new ArrayList<>();

    @AssertTrue(message = "End date must be on or after start date")
    public boolean isDateRangeValid() {
        return startDate == null || endDate == null || !endDate.isBefore(startDate);
    }

    public void addLocation(Location location) {
        locations.add(location);
        location.setTravelPlan(this);
    }

    public void removeLocation(Location location) {
        locations.remove(location);
        location.setTravelPlan(null);
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (currency == null) {
            currency = "USD";
        }
        if (isPublic == null) {
            isPublic = false;
        }
        if (version == null) {
            version = 1;
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @Override
    public boolean isNew() {
        return version == null;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = OffsetDateTime.now(ZoneOffset.UTC);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof TravelPlan that)) {
            return false;
        }
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}
