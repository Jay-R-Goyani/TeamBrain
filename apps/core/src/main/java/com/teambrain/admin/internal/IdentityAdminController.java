package com.teambrain.admin.internal;

import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.Tenants;
import com.teambrain.platform.ApiPaths;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// Source identities and their mapping to TeamBrain users (for resolving ambiguous ones by hand).
@RestController
@RequestMapping(ApiPaths.V1 + "/admin/identities")
class IdentityAdminController {

    private final SourceIdentities identities;
    private final Tenants tenants;

    IdentityAdminController(SourceIdentities identities, Tenants tenants) {
        this.identities = identities;
        this.tenants = tenants;
    }

    @GetMapping
    List<SourceIdentities.Identity> list(@RequestParam String tenant, @RequestParam(required = false) String source,
            @RequestParam(defaultValue = "false") boolean unmapped) {
        var t = tenants.findBySlug(tenant).orElseThrow(() -> new IllegalArgumentException("unknown tenant " + tenant));
        return identities.list(t.id(), source, unmapped);
    }

    record MappingRequest(UUID userId) {
    }

    /** Sets (or with userId=null, removes) the mapping by hand. Automatic mapping won't touch it after this. */
    @PutMapping("/{id}/mapping")
    SourceIdentities.Identity map(@PathVariable UUID id, @RequestBody MappingRequest req) {
        return identities.setMapping(id, req.userId());
    }

    /** Hands the identity back to automatic mapping. */
    @DeleteMapping("/{id}/mapping/lock")
    SourceIdentities.Identity unlock(@PathVariable UUID id) {
        return identities.unlock(id);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail invalid(IllegalArgumentException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }
}
