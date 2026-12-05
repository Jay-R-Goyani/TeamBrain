package com.teambrain.search;

import com.teambrain.documents.DocumentAccess;
import com.teambrain.documents.DocumentSearch.ChunkHit;
import com.teambrain.documents.DocumentSearch.DocumentInfo;
import com.teambrain.documents.DocumentSearch.Passage;
import com.teambrain.documents.DocumentSearch;
import com.teambrain.documents.SearchFilters;
import com.teambrain.indexing.Embeddings;
import com.teambrain.permissions.PermissionsProperties;
import com.teambrain.permissions.UserRef;
import com.teambrain.search.Reranker.Candidate;
import com.teambrain.search.internal.QueryUnderstanding;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Hybrid search over what the user may read.
 *
 * <ol>
 *   <li>Both retrievers run through {@link DocumentSearch}, which filters by tenant and ACL inside
 *       SQL: unauthorized chunks are never fetched.</li>
 *   <li>Reciprocal rank fusion: each chunk scores Σ weight / (k + rank) over the rankings it's in.
 *       Ranks, not raw scores, so text ranks and cosine similarities don't need calibrating.</li>
 *   <li>Chunks are grouped by document (best chunk represents it), then the top documents are
 *       reranked.</li>
 *   <li>Every document on the returned page passes {@link DocumentAccess#canRead} (the late check)
 *       before its title, link or snippet is built. Denied documents are dropped silently.</li>
 * </ol>
 */
@Service
public class SearchService {

    private static final Pattern HIGHLIGHT = Pattern.compile("\\[\\[(.*?)]]", Pattern.DOTALL);

    private final DocumentSearch retrieval;
    private final DocumentAccess access;
    private final Embeddings embeddings;
    private final Reranker reranker;
    private final SearchProperties props;
    private final PermissionsProperties permissions;
    private final QueryUnderstanding understanding;
    private final MeterRegistry meters;
    private final Traces traces;
    private final ExecutorService parallel = Executors.newVirtualThreadPerTaskExecutor();

    @PreDestroy
    void close() {
        parallel.shutdownNow();
    }
    private static final Logger log = LoggerFactory.getLogger(SearchService.class);

    SearchService(DocumentSearch retrieval, DocumentAccess access, Embeddings embeddings, Optional<Reranker> reranker,
            SearchProperties props, PermissionsProperties permissions, MeterRegistry meters, Traces traces) {
        this.traces = traces;
        this.permissions = permissions;
        this.retrieval = retrieval;
        this.access = access;
        this.embeddings = embeddings;
        this.reranker = reranker.orElse(null);
        this.props = props;
        this.understanding = new QueryUnderstanding(props.synonyms());
        this.meters = meters;
    }

    /** {@code offset}: where in the ranking to continue (the previous page's {@code nextOffset}); null = page × size. */
    public record SearchRequest(String query, SearchFilters filters, int page, int pageSize, Integer offset) {

        public SearchRequest(String query, SearchFilters filters, int page, int pageSize) {
            this(query, filters, page, pageSize, null);
        }

        /** The first page, no filters: for callers (agents) that may not know the document model. */
        public static SearchRequest firstPage(String query, int pageSize) {
            return new SearchRequest(query, SearchFilters.none(), 0, pageSize, null);
        }
    }

    /** Text with highlighted parts marked, so clients never have to render HTML from the server. */
    public record Segment(String text, boolean match) {
    }

    public record Result(UUID documentId, String title, String source, String docType, String url, String author,
            Instant updatedAt, String section, int passage, List<Segment> snippet, String matchedBy, double score) {
    }

    public record Response(String query, List<Result> results, int page, int pageSize, boolean hasMore,
            int nextOffset, String mode, String reranker, long tookMs) {
    }

    public Response search(UserRef user, SearchRequest request) {
        try (var step = traces.step("search")) {
            var response = search(user, request, step);
            step.tag("search.mode", response.mode()).tag("search.results", response.results().size())
                    .tag("search.page", response.page()).tag("search.has_more", response.hasMore());
            return response;
        }
    }

    private Response search(UserRef user, SearchRequest request, Traces.Step step) {
        var sample = Timer.start(meters);
        long started = System.nanoTime();
        int size = Math.max(1, Math.min(request.pageSize(), props.maxPageSize()));
        int page = Math.max(0, request.page());
        var asked = understanding.understand(request.query());
        var q = asked;
        var filters = request.filters() == null ? SearchFilters.none() : request.filters();
        if (q.text().isEmpty()) {
            return new Response(asked.text(), List.of(), page, size, false, 0, mode(false), rerankerName(), 0);
        }

        var fusion = fuse(user, q, filters);
        var ranked = rankDocuments(user, q, fusion.chunks());
        var results = new ArrayList<Result>();
        // continuing from where the previous page stopped means a document the late check skipped
        // never shifts the next page onto a result already shown
        int index = request.offset() != null ? Math.max(0, request.offset()) : page * size;
        var window = new ArrayList<DocCandidate>();
        // walk the ranking from the page start, skipping anything the late check refuses; checked a page at a
        // time in parallel, so documents waiting on their source don't add up
        var late = new LateChecks(user, ranked.stream().map(c -> c.documentId).toList(), size);
        while (index < ranked.size() && window.size() < size) {
            var c = ranked.get(index++);
            if (late.allowed(c.documentId)) {
                window.add(c);
            }
        }
        step.tag("search.candidates", ranked.size()).tag("permissions.checked", late.checked)
                .tag("permissions.denied", late.denied);
        var infos = retrieval.documents(user, window.stream().map(DocCandidate::documentId).toList());
        var passages = retrieval.passages(user, window.stream().map(c -> c.best.hit.chunkId()).toList(), q.text());
        for (var c : window) {
            DocumentInfo info = infos.get(c.documentId);
            Passage p = passages.get(c.best.hit.chunkId());
            if (info == null || p == null) {
                continue;  // changed between the checks: leave it out rather than guess
            }
            results.add(new Result(info.id(), info.title(), info.source(), info.docType(), safeUrl(info.url()), info.author(),
                    info.updatedAt(), p.heading(), p.ordinal(), segments(p.highlight()), c.matchedBy(), c.score));
        }
        boolean hasMore = index < ranked.size();
        long took = (System.nanoTime() - started) / 1_000_000;
        sample.stop(meters.timer("teambrain.search", "mode", mode(fusion.semantic())));
        meters.summary("teambrain.search.results").record(results.size());
        return new Response(asked.text(), results, page, size, hasMore, index, mode(fusion.semantic()), rerankerName(), took);
    }

    /** One retrieved passage for answering: authorized (early filter and late check) and complete. */
    public record Evidence(UUID documentId, UUID chunkId, int passage, String title, String url, String source,
            String docType, String section, String text, Instant updatedAt, double score) {
    }

    /** The best passages for a question, at most {@code perDocument} per document. */
    public List<Evidence> evidence(UserRef user, String question, int max, int perDocument) {
        try (var step = traces.step("search evidence").tag("search.max", max)) {
            var found = evidence(user, question, max, perDocument, step);
            step.tag("search.results", found.size());
            return found;
        }
    }

    private List<Evidence> evidence(UserRef user, String question, int max, int perDocument, Traces.Step step) {
        var q = understanding.understand(question);
        if (q.text().isEmpty()) {
            return List.of();
        }
        var fusion = fuse(user, q, SearchFilters.none());
        var chunks = fusion.chunks();
        step.tag("search.mode", mode(fusion.semantic())).tag("search.chunks", chunks.size());
        // documents in the same order search shows them (fused, then reranked), so an answer is built
        // from what the search page would put first; within a document, its best passages first
        var byDoc = new LinkedHashMap<UUID, List<FusedChunk>>();
        for (var c : chunks) {
            byDoc.computeIfAbsent(c.hit.documentId(), d -> new ArrayList<>()).add(c);
        }
        var picked = new ArrayList<FusedChunk>();
        var perDoc = new HashMap<UUID, Integer>();
        var ranking = rankDocuments(user, q, chunks);
        var late = new LateChecks(user, ranking.stream().map(d -> d.documentId).toList(), Math.max(1, max));
        for (var d : ranking) {
            if (picked.size() >= max) {
                break;
            }
            if (!late.allowed(d.documentId)) {
                continue;
            }
            for (var c : byDoc.getOrDefault(d.documentId, List.of())) {
                if (picked.size() >= max || perDoc.getOrDefault(d.documentId, 0) >= perDocument) {
                    break;
                }
                picked.add(c);
                perDoc.merge(d.documentId, 1, Integer::sum);
            }
        }
        step.tag("search.candidates", ranking.size()).tag("permissions.checked", late.checked)
                .tag("permissions.denied", late.denied);
        var infos = retrieval.documents(user, perDoc.keySet());
        var passages = retrieval.passages(user, picked.stream().map(c -> c.hit.chunkId()).toList(), q.text());
        var out = new ArrayList<Evidence>();
        for (var c : picked) {
            DocumentInfo info = infos.get(c.hit.documentId());
            Passage p = passages.get(c.hit.chunkId());
            if (info != null && p != null) {
                out.add(new Evidence(info.id(), p.chunkId(), p.ordinal(), info.title(), safeUrl(info.url()), info.source(),
                        info.docType(), p.heading(), p.content(), info.updatedAt(), c.score));
            }
        }
        return out;
    }

    /** A passage by its document and position, as the knowledge graph records its evidence. */
    public record PassageAddress(UUID documentId, int ordinal) {
    }

    /**
     * Evidence for answers from known passages (the graph's), with the same two permission checks
     * as {@link #evidence}: unreadable or missing ones are left out.
     */
    public List<Evidence> evidenceAt(UserRef user, List<PassageAddress> addresses) {
        if (addresses.isEmpty()) {
            return List.of();
        }
        var passages = retrieval.passagesAt(user, addresses.stream()
                .map(a -> new DocumentSearch.PassageRef(a.documentId(), a.ordinal())).toList());
        var docs = passages.keySet().stream().map(DocumentSearch.PassageRef::documentId).distinct().toList();
        var infos = retrieval.documents(user, docs);
        var allowed = access.canReadAll(user, infos.keySet());
        var out = new ArrayList<Evidence>();
        for (var a : addresses) {
            Passage p = passages.get(new DocumentSearch.PassageRef(a.documentId(), a.ordinal()));
            DocumentInfo info = infos.get(a.documentId());
            if (p != null && info != null && allowed.containsKey(a.documentId())
                    && allowed.get(a.documentId()).allowed()) {
                out.add(new Evidence(info.id(), p.chunkId(), p.ordinal(), info.title(), safeUrl(info.url()), info.source(),
                        info.docType(), p.heading(), p.content(), info.updatedAt(), 0));
            }
        }
        return out;
    }

    /** Which of these documents the user may still read right now (late check each). */
    public Set<UUID> stillReadable(UserRef user, Collection<UUID> documentIds) {
        var out = new HashSet<UUID>();
        access.canReadAll(user, documentIds).forEach((id, decision) -> {
            if (decision.allowed()) {
                out.add(id);
            }
        });
        return out;
    }

    /** How many readable documents match, overall and per group, with a few examples. */
    public record Tally(long total, Map<String, Long> groups, String groupBy, boolean partial, List<UUID> examples) {
    }

    /** Stale documents re-checked at their source per count; beyond this the count is marked partial. */
    static final int MAX_LATE_CHECKED_FOR_COUNT = 300;

    /** What to count (see {@link DocumentSearch.CountQuery}): kinds, field filters, creation dates, words, grouping. */
    public record CountFilter(List<String> docTypes, Map<String, List<String>> where, Instant createdAfter,
            Instant createdBefore, String text, String groupBy) {
    }

    /**
     * Counts what the user can read, never more: fresh documents are counted in SQL under the same
     * permission predicate as search; documents whose permissions are stale only count once the late
     * check (asking their source) confirms them, up to {@link #MAX_LATE_CHECKED_FOR_COUNT}; beyond that
     * the result says it's partial. Examples are late-checked too.
     */
    public Tally count(UserRef user, CountFilter filter, int examples) {
        try (var step = traces.step("count").tag("count.group_by", filter.groupBy())) {
            var tally = count(user, filter, examples, step);
            step.tag("count.total", tally.total()).tag("count.partial", tally.partial())
                    .tag("count.examples", tally.examples().size());
            return tally;
        }
    }

    private Tally count(UserRef user, CountFilter filter, int examples, Traces.Step step) {
        var query = new DocumentSearch.CountQuery(filter.docTypes(), filter.where(), filter.createdAfter(),
                filter.createdBefore(), filter.text(), filter.groupBy());
        var groups = new LinkedHashMap<>(retrieval.countFresh(user, query, permissions.maxStaleness()));
        var stale = retrieval.countStale(user, query, permissions.maxStaleness(), MAX_LATE_CHECKED_FOR_COUNT + 1);
        boolean partial = stale.size() > MAX_LATE_CHECKED_FOR_COUNT;
        var checked = stale.subList(0, Math.min(stale.size(), MAX_LATE_CHECKED_FOR_COUNT));
        step.tag("count.fresh_groups", groups.size()).tag("permissions.checked", checked.size());
        var allowed = access.canReadAll(user, checked.stream().map(DocumentSearch.CountCandidate::documentId).toList());
        for (var c : checked) {
            var decision = allowed.get(c.documentId());
            if (decision != null && decision.allowed()) {
                groups.merge(c.group(), 1L, Long::sum);
            }
        }
        var sorted = new LinkedHashMap<String, Long>();
        groups.entrySet().stream().filter(e -> e.getValue() > 0)
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        long total = sorted.values().stream().mapToLong(Long::longValue).sum();
        var picked = new ArrayList<UUID>();
        if (examples > 0 && total > 0) {
            var candidates = retrieval.countExamples(user, query, examples * 3);
            var ok = access.canReadAll(user, candidates);
            for (UUID id : candidates) {
                if (picked.size() < examples && ok.get(id) != null && ok.get(id).allowed()) {
                    picked.add(id);
                }
            }
        }
        meters.counter("teambrain.search.counts", "partial", String.valueOf(partial)).increment();
        return new Tally(total, query.groupBy() == null ? Map.of() : sorted, query.groupBy(), partial, picked);
    }

    /** Titles of readable documents; each passes the late check, like a search result. */
    public List<String> suggest(UserRef user, String prefix, int limit) {
        var q = understanding.understand(prefix);
        if (q.text().length() < 2) {
            return List.of();
        }
        int n = Math.max(1, Math.min(limit, 10));
        var suggestions = retrieval.titleSuggestions(user, q.text(), n * 2);
        var allowed = access.canReadAll(user, suggestions.stream().map(DocumentSearch.Suggestion::documentId).toList());
        return suggestions.stream()
                .filter(s -> allowed.containsKey(s.documentId()) && allowed.get(s.documentId()).allowed())
                .map(DocumentSearch.Suggestion::title).limit(n).toList();
    }

    public DocumentSearch.Facets filters(UserRef user) {
        return retrieval.facets(user, permissions.maxStaleness());
    }

    public record Preview(UUID documentId, String title, String source, String docType, String url, String author,
            Instant updatedAt, List<PreviewPassage> passages, Integer focus) {
    }

    public record PreviewPassage(int passage, String section, String text, List<Segment> highlight) {
    }

    /**
     * A readable document's metadata and text, checked from scratch on every call (never trusts an
     * earlier search). Empty when the user can't read it, exactly as when it doesn't exist.
     */
    public Optional<Preview> preview(UserRef user, UUID documentId, Integer focus, String query) {
        if (!access.canRead(user, documentId).allowed()) {
            return Optional.empty();
        }
        DocumentInfo info = retrieval.documents(user, List.of(documentId)).get(documentId);
        if (info == null) {
            return Optional.empty();
        }
        var passages = retrieval.documentPassages(user, documentId, 200);
        Map<UUID, Passage> highlighted = query == null || query.isBlank() ? Map.of()
                : retrieval.passages(user, passages.stream().map(Passage::chunkId).toList(), query);
        var out = new ArrayList<PreviewPassage>();
        for (var p : passages) {
            var h = highlighted.get(p.chunkId());
            out.add(new PreviewPassage(p.ordinal(), p.heading(), p.content(),
                    h == null || !h.highlight().contains("[[") ? List.of() : segments(h.highlight())));
        }
        return Optional.of(new Preview(info.id(), info.title(), info.source(), info.docType(), safeUrl(info.url()), info.author(),
                info.updatedAt(), out, focus));
    }

    // --- ranking ---------------------------------------------------------------------------------

    private static final class FusedChunk {
        final ChunkHit hit;
        double score;
        boolean keyword;
        boolean semantic;

        FusedChunk(ChunkHit hit) {
            this.hit = hit;
        }
    }

    private static final class DocCandidate {
        final UUID documentId;
        final FusedChunk best;
        double score;
        int chunks;
        boolean keyword;
        boolean semantic;

        DocCandidate(UUID documentId, FusedChunk best) {
            this.documentId = documentId;
            this.best = best;
        }

        UUID documentId() {
            return documentId;
        }

        String matchedBy() {
            return keyword && semantic ? "both" : keyword ? "keyword" : "semantic";
        }
    }

    /** {@code semantic}: whether vector search actually ran (false when embeddings are off or failed). */
    private record Fusion(List<FusedChunk> chunks, boolean semantic) {
    }

    private Fusion fuse(UserRef user, QueryUnderstanding.Query q, SearchFilters filters) {
        // the two retrievers are independent: run the semantic side (embedding + vector search)
        // while the keyword query runs
        Future<Optional<List<ChunkHit>>> semantic = parallel.submit(traces.wrap(() -> embeddings.embedQuery(q.text())
                .map(v -> retrieval.semantic(user, v, embeddings.model(), filters, props.candidates()))));
        var keyword = retrieval.keyword(user, q.keywordQuery(), filters, props.candidates());
        if (keyword.size() < FEW) {
            // almost nothing matches the words as typed: try the closest words in the company's documents
            // ("levae polcy"). Only then, since a real word the documents don't use ("stole") would
            // otherwise be "corrected" into a common one ("store") and drown the meaning-based matches.
            var corrected = understanding.withSpellings(q, retrieval.spellings(user, q.terms()));
            if (corrected != q) {
                keyword = retrieval.keyword(user, corrected.keywordQuery(), filters, props.candidates());
            }
        }
        Optional<List<ChunkHit>> semanticHits;
        try {
            semanticHits = semantic.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            semanticHits = Optional.empty();
        } catch (ExecutionException e) {
            // keyword results still stand; the semantic side is an enhancement
            log.warn("Semantic retrieval failed: {}", e.getCause().getClass().getSimpleName());
            semanticHits = Optional.empty();
        }
        var fused = new LinkedHashMap<UUID, FusedChunk>();
        int rank = 0;
        for (ChunkHit h : keyword) {
            var f = fused.computeIfAbsent(h.chunkId(), id -> new FusedChunk(h));
            f.score += props.keywordWeight() / (props.rrfK() + ++rank);
            f.keyword = true;
        }
        rank = 0;
        for (ChunkHit h : semanticHits.orElse(List.of())) {
            if (h.score() < props.semanticMinScore()) {
                break;  // sorted by similarity: the rest are weaker still
            }
            var f = fused.computeIfAbsent(h.chunkId(), id -> new FusedChunk(h));
            f.score += props.semanticWeight() / (props.rrfK() + ++rank);
            f.semantic = true;
        }
        if (q.recent() && !fused.isEmpty()) {
            boostRecent(user, fused.values());
        }
        var list = new ArrayList<>(fused.values());
        list.sort(Comparator.comparingDouble((FusedChunk f) -> f.score).reversed());
        return new Fusion(list, semanticHits.isPresent());
    }

    private static final int FEW = 3;

    // "latest updates": a match from this week outranks an equally good one from last year (up to 1.5x,
    // halving every 30 days of age)
    private void boostRecent(UserRef user, Collection<FusedChunk> chunks) {
        var updated = retrieval.documents(user, chunks.stream().map(f -> f.hit.documentId()).distinct().toList());
        Instant now = Instant.now();
        for (var f : chunks) {
            var info = updated.get(f.hit.documentId());
            if (info != null && info.updatedAt() != null) {
                double days = Math.max(0, Duration.between(info.updatedAt(), now).toDays());
                f.score *= 1 + 0.5 * Math.pow(0.5, days / 30);
            }
        }
    }

    private List<DocCandidate> rankDocuments(UserRef user, QueryUnderstanding.Query q, List<FusedChunk> fused) {
        var byDoc = new LinkedHashMap<UUID, DocCandidate>();
        for (var f : fused) {
            var d = byDoc.get(f.hit.documentId());
            if (d == null) {
                d = new DocCandidate(f.hit.documentId(), f);
                d.score = f.score;
                byDoc.put(d.documentId, d);
            } else if (d.chunks == 1) {
                // a second matching passage helps a little; long documents don't win on volume
                d.score += 0.3 * f.score;
            }
            d.chunks++;
            d.keyword |= f.keyword;
            d.semantic |= f.semantic;
        }
        var docs = new ArrayList<>(byDoc.values());
        docs.sort(Comparator.comparingDouble((DocCandidate d) -> d.score).reversed());
        if (reranker == null || docs.size() < 2) {
            return docs;
        }
        int n = Math.min(docs.size(), props.rerankTop());
        var top = docs.subList(0, n);
        var infos = retrieval.documents(user, top.stream().map(DocCandidate::documentId).toList());
        var passages = retrieval.passages(user, top.stream().map(d -> d.best.hit.chunkId()).toList(), null);
        var candidates = new ArrayList<Candidate>();
        for (var d : top) {
            var info = infos.get(d.documentId);
            var p = passages.get(d.best.hit.chunkId());
            candidates.add(new Candidate(d, info == null ? null : info.title(), p == null ? null : p.heading(),
                    p == null ? null : p.content(), d.score));
        }
        var reordered = new ArrayList<DocCandidate>();
        for (var c : reranker.rerank(q.text(), q.terms(), candidates)) {
            reordered.add((DocCandidate) c.key());
        }
        reordered.addAll(docs.subList(n, docs.size()));
        return reordered;
    }

    // links to the original source are only ever http(s): no javascript:, data: or file: URLs reach a browser
    static String safeUrl(String url) {
        if (url == null) {
            return null;
        }
        String lower = url.strip().toLowerCase(Locale.ROOT);
        return lower.startsWith("https://") || lower.startsWith("http://") ? url.strip() : null;
    }

    static List<Segment> segments(String highlighted) {
        var out = new ArrayList<Segment>();
        if (highlighted == null) {
            return out;
        }
        var m = HIGHLIGHT.matcher(highlighted);
        int at = 0;
        while (m.find()) {
            if (m.start() > at) {
                out.add(new Segment(highlighted.substring(at, m.start()), false));
            }
            out.add(new Segment(m.group(1), true));
            at = m.end();
        }
        if (at < highlighted.length()) {
            out.add(new Segment(highlighted.substring(at), false));
        }
        return out;
    }

    private static String mode(boolean semantic) {
        return semantic ? "hybrid" : "keyword";
    }

    private String rerankerName() {
        return reranker == null ? "none" : reranker.name();
    }

    /** Late checks along a ranking: asked for one document, it checks it and the next ones in parallel. */
    private final class LateChecks {

        private final UserRef user;
        private final List<UUID> order;
        private final Map<UUID, Integer> position = new HashMap<>();
        private final Map<UUID, Boolean> known = new HashMap<>();
        private final int batch;
        int checked;
        int denied;

        LateChecks(UserRef user, List<UUID> order, int batch) {
            this.user = user;
            this.order = order;
            this.batch = Math.max(1, batch);
            for (int i = 0; i < order.size(); i++) {
                position.putIfAbsent(order.get(i), i);
            }
        }

        boolean allowed(UUID id) {
            Boolean k = known.get(id);
            if (k != null) {
                return k;
            }
            var next = new ArrayList<UUID>();
            next.add(id);
            for (int i = position.getOrDefault(id, order.size()) + 1; i < order.size() && next.size() < batch; i++) {
                if (!known.containsKey(order.get(i)) && !next.contains(order.get(i))) {
                    next.add(order.get(i));
                }
            }
            try (var step = traces.step("permission checks").tag("permissions.documents", next.size())) {
                int before = denied;
                access.canReadAll(user, next).forEach((d, decision) -> {
                    known.put(d, decision.allowed());
                    checked++;
                    if (!decision.allowed()) {
                        denied++;
                    }
                });
                step.tag("permissions.denied", denied - before);
            }
            return known.getOrDefault(id, false);
        }
    }
}
