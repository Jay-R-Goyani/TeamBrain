package com.teambrain.graph.internal;

import com.teambrain.graph.EntityType;
import com.teambrain.graph.ExpertFinder;
import com.teambrain.graph.GraphProperties;
import com.teambrain.graph.KnowledgeGraph.EntityRef;
import com.teambrain.graph.KnowledgeGraph.EntityView;
import com.teambrain.graph.KnowledgeGraph.Neighborhood;
import com.teambrain.graph.KnowledgeGraph.RelatedEntity;
import com.teambrain.graph.KnowledgeGraph;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.permissions.CurrentUsers;
import com.teambrain.platform.ApiPaths;
import com.teambrain.shared.RateLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Tag(name = "Knowledge graph", description = "People with evidence-backed experience, and what the graph knows about "
        + "projects, services, technologies and teams. Only facts backed by documents the caller can read are returned.")
class GraphController {

    private final ExpertFinder experts;
    private final KnowledgeGraph graph;
    private final CurrentUsers currentUsers;
    private final RateLimiter limiter;
    private final GraphProperties props;
    private final MeterRegistry meters;

    GraphController(ExpertFinder experts, KnowledgeGraph graph, CurrentUsers currentUsers, RateLimiter limiter,
            GraphProperties props, MeterRegistry meters) {
        this.experts = experts;
        this.graph = graph;
        this.currentUsers = currentUsers;
        this.limiter = limiter;
        this.props = props;
        this.meters = meters;
    }

    @Operation(summary = "People who may help with a topic, ranked by evidence the caller can read")
    @GetMapping(ApiPaths.V1 + "/experts")
    ExpertFinder.Result experts(Authentication auth, @RequestParam String q, @RequestParam(defaultValue = "5") int limit) {
        var user = user(auth);
        if (q.isBlank() || q.length() > 500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "q must be 1-500 characters");
        }
        if (limit < 1 || limit > props.maxResults()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be 1-" + props.maxResults());
        }
        var sample = Timer.start(meters);
        var result = experts.find(user.ref(), q.strip(), limit);
        sample.stop(meters.timer("teambrain.graph.experts"));
        return result;
    }

    @Operation(summary = "Entities whose name matches, that the caller can see")
    @GetMapping(ApiPaths.V1 + "/graph/entities")
    List<EntityRef> search(Authentication auth, @RequestParam String q, @RequestParam(required = false) String type,
            @RequestParam(defaultValue = "10") int limit) {
        var user = user(auth);
        if (q.isBlank() || q.length() > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "q must be 1-200 characters");
        }
        if (limit < 1 || limit > 25) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be 1-25");
        }
        return graph.search(user.ref(), q.strip(), type(type), limit);
    }

    @Operation(summary = "One entity with its relationships and their evidence (404 when missing or not visible)")
    @GetMapping(ApiPaths.V1 + "/graph/entities/{id}")
    EntityView entity(Authentication auth, @PathVariable UUID id) {
        return graph.entity(user(auth).ref(), id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "entity not found"));
    }

    @Operation(summary = "Projects and services related to this one, with the reasons")
    @GetMapping(ApiPaths.V1 + "/graph/entities/{id}/related")
    List<RelatedEntity> related(Authentication auth, @PathVariable UUID id) {
        var user = user(auth);
        if (graph.entity(user.ref(), id).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "entity not found");
        }
        return graph.related(user.ref(), id);
    }

    @Operation(summary = "The entity's neighbourhood: nodes and relationships up to depth 2, each with evidence the caller can read "
            + "(404 when missing or not visible)")
    @GetMapping(ApiPaths.V1 + "/graph/entities/{id}/graph")
    Neighborhood explore(Authentication auth, @PathVariable UUID id, @RequestParam(defaultValue = "1") int depth,
            @RequestParam(defaultValue = "30") int maxNodes) {
        var user = user(auth);
        if (depth < 1 || depth > 2) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "depth must be 1 or 2");
        }
        if (maxNodes < 5 || maxNodes > 60) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "maxNodes must be 5-60");
        }
        return graph.explore(user.ref(), id, depth, maxNodes)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "entity not found"));
    }

    private static EntityType type(String type) {
        if (type == null || type.isBlank()) {
            return null;
        }
        try {
            return EntityType.valueOf(type.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown entity type");
        }
    }

    private CurrentUser user(Authentication auth) {
        var user = currentUsers.resolve(auth).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.FORBIDDEN, "no TeamBrain user for this token"));
        if (!limiter.allow("graph:" + user.ref().userId(), props.requestsPerMinute())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many requests, try again in a minute");
        }
        return user;
    }
}
