package sumdu.edu.ua.travelapi.controller;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConversionException;
import org.springframework.web.servlet.function.HandlerFilterFunction;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;
import sumdu.edu.ua.travelapi.dto.ConflictResponse;
import sumdu.edu.ua.travelapi.dto.CreateLocationRequest;
import sumdu.edu.ua.travelapi.dto.CreateTravelPlanRequest;
import sumdu.edu.ua.travelapi.dto.ErrorResponse;
import sumdu.edu.ua.travelapi.dto.LocationResponse;
import sumdu.edu.ua.travelapi.dto.TravelPlanResponse;
import sumdu.edu.ua.travelapi.dto.UpdateLocationRequest;
import sumdu.edu.ua.travelapi.dto.UpdateTravelPlanRequest;
import sumdu.edu.ua.travelapi.exception.OptimisticLockConflictException;
import sumdu.edu.ua.travelapi.exception.ResourceNotFoundException;
import sumdu.edu.ua.travelapi.exception.ValidationException;
import sumdu.edu.ua.travelapi.service.LocationService;
import sumdu.edu.ua.travelapi.service.TravelPlanService;
import tools.jackson.core.JacksonException;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Configuration
@RequiredArgsConstructor
public class TravelApiRoutes {

    private final TravelPlanService planService;
    private final LocationService stopService;
    private final Validator beanValidator;

    @Bean
    public RouterFunction<ServerResponse> apiEndpoints() {
        return RouterFunctions.route()
                .GET("/api/travel-plans", this::handleListPlans)
                .POST("/api/travel-plans", this::handleCreatePlan)
                .GET("/api/travel-plans/{id}", this::handleFetchPlan)
                .PUT("/api/travel-plans/{id}", this::handleModifyPlan)
                .DELETE("/api/travel-plans/{id}", this::handleRemovePlan)
                .POST("/api/travel-plans/{id}/locations", this::handleAppendStop)
                .PUT("/api/locations/{id}", this::handleEditStop)
                .DELETE("/api/locations/{id}", this::handleRemoveStop)
                .filter(apiBoundaryFilter())
                .build();
    }

    private ServerResponse handleListPlans(ServerRequest req) {
        Integer page = parseOptionalInt(req, "page");
        Integer size = parseOptionalInt(req, "size");
        return jsonReply(HttpStatus.OK, planService.listTravelPlans(page, size));
    }

    private ServerResponse handleCreatePlan(ServerRequest req) throws Exception {
        CreateTravelPlanRequest dto = readValidatedBody(req, CreateTravelPlanRequest.class);
        TravelPlanResponse saved = planService.createTravelPlan(dto);
        return jsonReply(HttpStatus.CREATED, saved);
    }

    private ServerResponse handleFetchPlan(ServerRequest req) {
        UUID planId = parseUuidParam(req);
        return jsonReply(HttpStatus.OK, planService.getTravelPlanById(planId));
    }

    private ServerResponse handleModifyPlan(ServerRequest req) throws Exception {
        UUID planId = parseUuidParam(req);
        UpdateTravelPlanRequest dto = readValidatedBody(req, UpdateTravelPlanRequest.class);
        return jsonReply(HttpStatus.OK, planService.updateTravelPlan(planId, dto));
    }

    private ServerResponse handleRemovePlan(ServerRequest req) {
        UUID planId = parseUuidParam(req);
        planService.deleteTravelPlan(planId);
        return emptyNoContent();
    }

    private ServerResponse handleAppendStop(ServerRequest req) throws Exception {
        UUID planId = parseUuidParam(req);
        CreateLocationRequest dto = readValidatedBody(req, CreateLocationRequest.class);
        LocationResponse added = stopService.appendStop(planId, dto);
        return jsonReply(HttpStatus.CREATED, added);
    }

    private ServerResponse handleEditStop(ServerRequest req) throws Exception {
        UUID stopId = parseUuidParam(req);
        UpdateLocationRequest dto = readValidatedBody(req, UpdateLocationRequest.class);
        return jsonReply(HttpStatus.OK, stopService.editStop(stopId, dto));
    }

    private ServerResponse handleRemoveStop(ServerRequest req) {
        UUID stopId = parseUuidParam(req);
        stopService.removeStop(stopId);
        return emptyNoContent();
    }

    private <T> T readValidatedBody(ServerRequest req, Class<T> bodyType) throws Exception {
        final T payload;
        try {
            payload = req.body(bodyType);
        } catch (Exception ex) {
            throw new ValidationException("Malformed JSON or invalid field format");
        }
        Set<ConstraintViolation<T>> issues = beanValidator.validate(payload);
        if (!issues.isEmpty()) {
            List<String> messages = issues.stream()
                    .map(ConstraintViolation::getMessage)
                    .sorted()
                    .toList();
            throw new ValidationException(messages);
        }
        return payload;
    }

    private UUID parseUuidParam(ServerRequest req) {
        try {
            return UUID.fromString(req.pathVariable("id"));
        } catch (IllegalArgumentException ex) {
            throw new ValidationException("Identifier must be a valid UUID");
        }
    }

    private Integer parseOptionalInt(ServerRequest req, String queryKey) {
        return req.param(queryKey).map(raw -> {
            try {
                return Integer.valueOf(raw);
            } catch (NumberFormatException ex) {
                throw new ValidationException("Query parameter '" + queryKey + "' must be an integer");
            }
        }).orElse(null);
    }

    private HandlerFilterFunction<ServerResponse, ServerResponse> apiBoundaryFilter() {
        return (req, next) -> {
            try {
                return next.handle(req);
            } catch (ValidationException | HttpMessageConversionException | JacksonException ex) {
                List<String> details = ex instanceof ValidationException ve
                        ? ve.getDetails()
                        : List.of("Invalid request payload");
                return jsonReply(HttpStatus.BAD_REQUEST, ErrorResponse.builder()
                        .error("Validation error")
                        .details(details)
                        .timestamp(Instant.now())
                        .build());
            } catch (ResourceNotFoundException ex) {
                return jsonReply(HttpStatus.NOT_FOUND, ErrorResponse.builder()
                        .error(ex.getMessage())
                        .timestamp(Instant.now())
                        .build());
            } catch (OptimisticLockConflictException ex) {
                return jsonReply(HttpStatus.CONFLICT, ConflictResponse.builder()
                        .error(ex.getMessage())
                        .currentVersion(ex.getCurrentVersion())
                        .message("Please refresh and try again")
                        .build());
            } catch (Exception ex) {
                log.error("Unhandled API failure on {} {}", req.method(), req.path(), ex);
                return jsonReply(HttpStatus.INTERNAL_SERVER_ERROR, ErrorResponse.builder()
                        .error("Internal server error")
                        .timestamp(Instant.now())
                        .build());
            }
        };
    }

    private ServerResponse jsonReply(HttpStatus code, Object body) {
        return ServerResponse.status(code)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Content-Type-Options", "nosniff")
                .header("X-Frame-Options", "DENY")
                .header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
                .body(body);
    }

    private ServerResponse emptyNoContent() {
        return ServerResponse.noContent()
                .header("X-Content-Type-Options", "nosniff")
                .header("X-Frame-Options", "DENY")
                .header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
                .build();
    }
}
