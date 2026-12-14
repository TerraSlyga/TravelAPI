package sumdu.edu.ua.travelapi.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import sumdu.edu.ua.travelapi.entity.Location;

import java.util.List;
import java.util.UUID;

public interface LocationRepository extends JpaRepository<Location, UUID> {

    List<Location> findByTravelPlanIdOrderByVisitOrderAsc(UUID travelPlanId);

    long countByTravelPlanId(UUID travelPlanId);

    @Query("SELECT COALESCE(MAX(l.visitOrder), 0) FROM Location l WHERE l.travelPlan.id = :travelPlanId")
    Integer findMaxVisitOrderByTravelPlanId(@Param("travelPlanId") UUID travelPlanId);

    boolean existsByTravelPlanIdAndVisitOrder(UUID travelPlanId, Integer visitOrder);

    void deleteByTravelPlanId(UUID travelPlanId);
}
