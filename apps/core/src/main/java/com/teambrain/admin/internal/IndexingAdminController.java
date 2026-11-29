package com.teambrain.admin.internal;

import com.teambrain.identity.Tenants;
import com.teambrain.indexing.IndexingService;
import com.teambrain.platform.ApiPaths;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

// Indexing status, full re-index and retry of parked failures (role teambrain-admin).
@RestController
@RequestMapping(ApiPaths.V1 + "/admin/indexing")
class IndexingAdminController {

    private final IndexingService indexing;
    private final Tenants tenants;

    IndexingAdminController(IndexingService indexing, Tenants tenants) {
        this.indexing = indexing;
        this.tenants = tenants;
    }

    @GetMapping("/status")
    IndexingService.Status status(@RequestParam String tenant) {
        return indexing.status(tenant(tenant));
    }

    @PostMapping("/reindex")
    Map<String, Integer> reindex(@RequestParam String tenant) {
        return Map.of("queued", indexing.reindexAll(tenant(tenant)));
    }

    @PostMapping("/retry")
    Map<String, Integer> retry(@RequestParam String tenant) {
        return Map.of("requeued", indexing.retryFailed(tenant(tenant)));
    }

    private UUID tenant(String slug) {
        return tenants.findBySlug(slug).map(t -> t.id())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown tenant " + slug));
    }
}
