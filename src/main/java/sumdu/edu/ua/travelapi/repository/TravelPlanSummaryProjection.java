package sumdu.edu.ua.travelapi.repository;

import sumdu.edu.ua.travelapi.entity.TravelPlan;

public interface TravelPlanSummaryProjection {

    TravelPlan getTravelPlan();

    long getLocationCount();
}
