package sumdu.edu.ua.travelapi.repository;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import sumdu.edu.ua.travelapi.entity.TravelPlan;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TravelPlanRepository extends JpaRepository<TravelPlan, UUID> {

    @EntityGraph(attributePaths = "locations")
    @Query("SELECT tp FROM TravelPlan tp WHERE tp.id = :id")
    Optional<TravelPlan> findByIdWithLocations(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT tp FROM TravelPlan tp WHERE tp.id = :id")
    Optional<TravelPlan> findByIdForUpdate(@Param("id") UUID id);

    @Query("""
            SELECT tp AS travelPlan,
                   (SELECT COUNT(l.id) FROM Location l WHERE l.travelPlan = tp) AS locationCount
            FROM TravelPlan tp
            ORDER BY tp.updatedAt DESC
            """)
    List<TravelPlanSummaryProjection> findAllWithLocationCount();

    @Query("""
            SELECT tp AS travelPlan,
                   (SELECT COUNT(l.id) FROM Location l WHERE l.travelPlan = tp) AS locationCount
            FROM TravelPlan tp
            ORDER BY tp.updatedAt DESC
            """)
    List<TravelPlanSummaryProjection> findAllWithLocationCount(Pageable pageable);

    @Query("SELECT tp.version FROM TravelPlan tp WHERE tp.id = :id")
    Optional<Integer> findVersionById(@Param("id") UUID id);

    Page<TravelPlan> findAllByOrderByUpdatedAtDesc(Pageable pageable);

    Page<TravelPlan> findByIsPublicTrueOrderByUpdatedAtDesc(Pageable pageable);
}
