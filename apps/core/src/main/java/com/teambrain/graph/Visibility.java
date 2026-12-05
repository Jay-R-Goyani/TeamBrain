package com.teambrain.graph;

import com.teambrain.documents.DocumentAccess;
import com.teambrain.documents.DocumentSearch.DocumentInfo;
import com.teambrain.documents.DocumentSearch;
import com.teambrain.graph.internal.GraphRepository.Edge;
import com.teambrain.identity.Users;
import com.teambrain.permissions.UserRef;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What one user may see of the graph, for one request. A fact is only as visible as its evidence:
 * a document counts only if it passes the same SQL permission filter as search and then the late
 * check ({@link DocumentAccess#canRead}), which re-verifies stale permissions and denies on any
 * doubt. People are visible to everyone in their tenant while their account is active.
 */
final class Visibility {

    private final UserRef user;
    private final DocumentSearch search;
    private final DocumentAccess access;
    private final Users users;
    private final int maxDocuments;
    private final Map<UUID, DocumentInfo> readable = new HashMap<>();
    private final Map<UUID, Boolean> checked = new HashMap<>();
    private final Map<UUID, Boolean> active = new HashMap<>();

    Visibility(UserRef user, DocumentSearch search, DocumentAccess access, Users users, int maxDocuments) {
        this.user = user;
        this.search = search;
        this.access = access;
        this.users = users;
        this.maxDocuments = maxDocuments;
    }

    UserRef user() {
        return user;
    }

    /**
     * Checks these documents (strongest evidence first; at most the configured number per request)
     * and remembers the readable ones.
     */
    void check(Collection<UUID> documentIds) {
        var todo = new LinkedHashSet<UUID>();
        for (UUID id : documentIds) {
            if (id != null && !checked.containsKey(id) && checked.size() + todo.size() < maxDocuments) {
                todo.add(id);
            }
        }
        if (todo.isEmpty()) {
            return;
        }
        var infos = search.documents(user, todo);
        var decisions = access.canReadAll(user, infos.keySet());
        for (UUID id : todo) {
            var info = infos.get(id);
            boolean ok = info != null && decisions.containsKey(id) && decisions.get(id).allowed();
            checked.put(id, ok);
            if (ok) {
                readable.put(id, info);
            }
        }
    }

    /** Readable after {@link #check}; anything never checked counts as unreadable. */
    boolean readable(UUID documentId) {
        return documentId != null && readable.containsKey(documentId);
    }

    DocumentInfo info(UUID documentId) {
        return readable.get(documentId);
    }

    /** Directory evidence (team membership) is visible to everyone; other evidence needs its document. */
    boolean visible(UUID documentId, EvidenceKind kind) {
        return kind == EvidenceKind.DIRECTORY || readable(documentId);
    }

    boolean activePerson(UUID appUserId) {
        return appUserId != null && active.computeIfAbsent(appUserId, id -> users.find(user.tenantId(), id)
                .map(u -> "active".equals(u.status())).orElse(false));
    }

    static List<UUID> documents(Collection<Edge> edges) {
        var out = new LinkedHashSet<UUID>();
        edges.forEach(e -> e.evidence().forEach(v -> {
            if (v.documentId() != null) {
                out.add(v.documentId());
            }
        }));
        return List.copyOf(out);
    }
}
