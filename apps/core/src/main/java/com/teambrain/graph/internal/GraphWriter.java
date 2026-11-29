package com.teambrain.graph.internal;

import com.teambrain.documents.graph.GraphSource;
import com.teambrain.graph.EntityType;
import com.teambrain.graph.EvidenceKind;
import com.teambrain.graph.GraphProperties;
import com.teambrain.graph.Relation;
import com.teambrain.graph.internal.Extractor.Ref;
import com.teambrain.identity.Users.DirectoryEntry;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Turns extractions into rows: entities found or created, relationships, and their evidence. */
@Component
public class GraphWriter {

    public static final String VERSION = Extractor.VERSION;

    private final GraphSource source;
    private final GraphRepository graph;
    private final GraphProperties props;

    GraphWriter(GraphSource source, GraphRepository graph, GraphProperties props) {
        this.source = source;
        this.graph = graph;
        this.props = props;
    }

    /** People, teams and memberships from the directory; earlier directory evidence is replaced. */
    public void directory(UUID tenantId, List<DirectoryEntry> entries) {
        graph.forgetDirectory(tenantId);
        var teams = new HashMap<String, UUID>();
        for (var e : entries) {
            var attributes = new LinkedHashMap<String, Object>();
            attributes.put("email", e.email());
            if (e.title() != null) {
                attributes.put("title", e.title());
            }
            if (!e.teams().isEmpty()) {
                attributes.put("team", e.teams().getFirst().name());
            }
            UUID person = graph.entity(tenantId, EntityType.PERSON, e.email().toLowerCase(Locale.ROOT), e.displayName(), e.id(),
                    attributes);
            for (var t : e.teams()) {
                UUID team = teams.computeIfAbsent(t.key(), k -> graph.entity(tenantId, EntityType.TEAM, k, t.name(), null,
                        Map.of()));
                UUID edge = graph.edge(tenantId, person, Relation.MEMBER_OF, team);
                graph.evidence(tenantId, edge, null, null, EvidenceKind.DIRECTORY, "Member of " + t.name()
                        + " in the company directory", props.weight(EvidenceKind.DIRECTORY), null, VERSION);
            }
        }
    }

    /** A batch's view of one tenant: its directory and the project names known so far. */
    public Session session(UUID tenantId, List<DirectoryEntry> entries) {
        var projects = graph.names(tenantId, EntityType.PROJECT);
        var services = graph.names(tenantId, EntityType.SERVICE);
        return new Session(tenantId, new Extractor(new Directory(entries), projects, services), projects);
    }

    public final class Session {

        private final UUID tenantId;
        private final Extractor extractor;
        private final Map<String, String> projects;
        private final Map<String, UUID> ids = new HashMap<>();

        private Session(UUID tenantId, Extractor extractor, Map<String, String> projects) {
            this.tenantId = tenantId;
            this.extractor = extractor;
            this.projects = projects;
        }

        /** Replaces everything this document says with what its current version says. */
        public void write(UUID documentId, long version) {
            var doc = source.find(tenantId, documentId);
            graph.forgetDocument(tenantId, documentId);
            if (doc.isEmpty()) {
                // deleted since it was picked: nothing of it remains
                graph.deleted(tenantId, documentId, version, VERSION);
                return;
            }
            var found = extractor.extract(doc.get(), source.passages(tenantId, documentId));
            found.aliases().forEach((ref, names) -> {
                UUID id = id(ref);
                names.forEach(n -> graph.alias(tenantId, id, n));
                if (ref.type() == EntityType.PROJECT) {
                    // later documents in this batch then recognize the name too
                    projects.putIfAbsent(ref.key(), ref.name());
                    names.forEach(n -> projects.putIfAbsent(Keys.project(n), ref.name()));
                }
            });
            for (var f : found.facts()) {
                UUID edge = graph.edge(tenantId, id(f.source()), f.relation(), id(f.target()));
                graph.evidence(tenantId, edge, documentId, f.passage(), f.kind(), f.snippet(), props.weight(f.kind()),
                        doc.get().updatedAt(), VERSION);
            }
            graph.processed(tenantId, documentId, doc.get().version(), VERSION, found.unresolved());
        }

        private UUID id(Ref ref) {
            return ids.computeIfAbsent(ref.type() + ":" + ref.key(), k -> graph.find(tenantId, ref.type(), ref.key())
                    .map(GraphRepository.Entity::id)
                    // people and teams exist from the directory; anything else is created on first sight
                    .orElseGet(() -> {
                        if (ref.type().fromDirectory()) {
                            throw new IllegalStateException(ref.type() + " " + ref.key() + " isn't in the directory graph yet");
                        }
                        return graph.entity(tenantId, ref.type(), ref.key(), ref.name(), null, Map.of());
                    }));
        }
    }
}
