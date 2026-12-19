package sumdu.edu.ua.travelapi.entity;

import jakarta.persistence.CheckConstraint;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(
        name = "locations",
        uniqueConstraints = {
                @UniqueConstraint(name = "unique_plan_order", columnNames = {"travel_plan_id", "visit_order"})
        },
        indexes = {
                @Index(name = "idx_locations_plan_order", columnList = "travel_plan_id, visit_order"),
                @Index(name = "idx_locations_coordinates", columnList = "latitude, longitude")
        },
        check = {
                @CheckConstraint(
                        name = "check_coordinates_lat",
                        constraint = "latitude IS NULL OR latitude BETWEEN -90 AND 90"
                ),
                @CheckConstraint(
                        name = "check_coordinates_lng",
                        constraint = "longitude IS NULL OR longitude BETWEEN -180 AND 180"
                ),
                @CheckConstraint(
                        name = "check_location_dates",
                        constraint = "departure_date IS NULL OR arrival_date IS NULL OR departure_date >= arrival_date"
                ),
                @CheckConstraint(
                        name = "check_location_budget",
                        constraint = "budget IS NULL OR budget >= 0"
                )
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = "travelPlan")
public class Location implements Persistable<UUID> {

    @Id
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @NotNull(message = "Travel plan is required")
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(
            name = "travel_plan_id",
            nullable = false,
            foreignKey = @ForeignKey(name = "fk_locations_travel_plan")
    )
    @OnDelete(action = OnDeleteAction.CASCADE)
    private TravelPlan travelPlan;

    @NotBlank(message = "Location name is required")
    @Size(max = 200, message = "Location name must not exceed 200 characters")
    @Column(
            name = "name",
            nullable = false,
            length = 200,
            check = @CheckConstraint(name = "check_location_name", constraint = "LENGTH(TRIM(name)) > 0")
    )
    private String name;

    @Column(name = "address", columnDefinition = "TEXT")
    private String address;

    @DecimalMin(value = "-90.000000", message = "Latitude must be between -90 and 90")
    @DecimalMax(value = "90.000000", message = "Latitude must be between -90 and 90")
    @Digits(integer = 4, fraction = 6, message = "Latitude must have at most 4 integer digits and 6 decimal places")
    @Column(name = "latitude", precision = 10, scale = 6)
    private BigDecimal latitude;

    @DecimalMin(value = "-180.000000", message = "Longitude must be between -180 and 180")
    @DecimalMax(value = "180.000000", message = "Longitude must be between -180 and 180")
    @Digits(integer = 5, fraction = 6, message = "Longitude must have at most 5 integer digits and 6 decimal places")
    @Column(name = "longitude", precision = 11, scale = 6)
    private BigDecimal longitude;

    @Positive(message = "Visit order must be greater than 0")
    @Column(
            name = "visit_order",
            check = @CheckConstraint(name = "check_visit_order_positive", constraint = "visit_order > 0")
    )
    private Integer visitOrder;

    @Column(name = "arrival_date")
    private OffsetDateTime arrivalDate;

    @Column(name = "departure_date")
    private OffsetDateTime departureDate;

    @DecimalMin(value = "0.00", message = "Budget must be non-negative")
    @Digits(integer = 8, fraction = 2, message = "Budget must have at most 8 integer digits and 2 decimal places")
    @Column(name = "budget", precision = 10, scale = 2)
    private BigDecimal budget;

    @Column(name = "notes", columnDefinition = "TEXT")
    private String notes;

    @Version
    @Positive(message = "Version must be greater than 0")
    @Column(
            name = "version",
            nullable = false,
            check = @CheckConstraint(name = "check_location_version_positive", constraint = "version > 0")
    )
    @ColumnDefault("1")
    private Integer version;

    @Column(name = "created_at", nullable = false, updatable = false)
    @ColumnDefault("NOW()")
    private OffsetDateTime createdAt;

    @AssertTrue(message = "Departure date must be on or after arrival date")
    public boolean isDateRangeValid() {
        return arrivalDate == null || departureDate == null || !departureDate.isBefore(arrivalDate);
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (version == null) {
            version = 1;
        }
        if (createdAt == null) {
            createdAt = OffsetDateTime.now(ZoneOffset.UTC);
        }
    }

    @Override
    public boolean isNew() {
        return version == null;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Location that)) {
            return false;
        }
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}
