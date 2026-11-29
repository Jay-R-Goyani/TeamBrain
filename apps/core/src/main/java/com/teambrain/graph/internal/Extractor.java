package com.teambrain.graph.internal;

import com.teambrain.documents.graph.GraphSource.GraphDocument;
import com.teambrain.documents.graph.GraphSource.Passage;
import com.teambrain.graph.EntityType;
import com.teambrain.graph.EvidenceKind;
import com.teambrain.graph.Relation;
import com.teambrain.graph.internal.Directory.Person;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rules that turn one document into graph facts, each with the evidence behind it. Deterministic
 * and model-free (version {@value #VERSION}): the same document always gives the same facts.
 *
 * <p>What counts as what:
 * <ul>
 *   <li>The document's subject (project or service): its {@code project}/{@code service} metadata,
 *       a {@code #project-x} channel, or a project named in the title; failing those, the one
 *       project its text keeps naming.</li>
 *   <li>Direct evidence: owners listed under an "Owners" heading or on "Owner:" lines, the
 *       ticket's assignee, the author, people named in a decision.</li>
 *   <li>Participation: speaking in a thread ({@code **Name**: …} or Slack's {@code Name (time): …}).
 *       What someone discusses counts only from their own lines.</li>
 *   <li>Mention: a person named anywhere else is recorded as mentioned, which never counts as
 *       having worked on something.</li>
 * </ul>
 */
final class Extractor {

    static final String VERSION = "rules-v1";

    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+?)\\s*#*$");
    // small sections are merged into one chunk with their heading kept as a bare line ("Owners")
    private static final Pattern BARE_HEADING = Pattern.compile("^\\p{Lu}[\\p{L} &/-]{1,40}$");
    // a ticket's project field is often just the key prefix ("MOB"): only a project already known by it counts
    private static final Pattern PROJECT_KEY = Pattern.compile("^[A-Z][A-Z0-9]{1,9}$");
    private static final Pattern KAYZEN_SPEAKER = Pattern.compile("^\\*\\*([^*]{2,80})\\*\\*:\\s*(.*)$");
    private static final Pattern SLACK_SPEAKER = Pattern.compile("^([^():\\n]{2,80}?) \\([^)]*\\d[^)]*\\):\\s*(.*)$");
    private static final Pattern LIST_ENTRY = Pattern.compile("^\\s*[-*]\\s*(?:\\*\\*)?([^:*]{1,60}?)(?:\\*\\*)?:\\s*(.+)$");
    private static final Pattern OWNER_LINE = Pattern.compile("(?i)^\\s*[-*]?\\s*(?:\\*\\*)?owners?(?:\\*\\*)?:\\s*(.+)$");
    private static final Pattern OWNED_BY = Pattern.compile("(?i)\\bowned by (?:the )?([A-Z][\\w&-]*(?: [A-Z][\\w&-]*){0,3})(?: team)?");
    private static final Pattern DECIDED_BY = Pattern.compile("(?i)^\\s*[-*]?\\s*(?:\\*\\*)?decided by(?:\\*\\*)?:\\s*(.+)$");
    private static final Pattern DECISION_LINE = Pattern.compile("(?i)^\\s*[-*]?\\s*(?:\\*\\*)?(?:decision|decided)(?:\\*\\*)?:\\s*(.+)$");
    private static final Pattern PROJECT_PHRASE = Pattern.compile("\\bProject ([A-Z][a-zA-Z0-9]+(?: [A-Z][a-zA-Z0-9]+)?)\\b");
    private static final Pattern SERVICE_PHRASE = Pattern.compile("\\b([A-Z][a-zA-Z]+(?: [A-Z][a-zA-Z]+)?) (API|Service)\\b");
    // capitalized words that make "<word> Service" a phrase, not a service name
    private static final Set<String> NOT_SERVICES = Set.of("customer", "the", "our", "this", "that", "web", "public",
            "field", "self", "managed", "a", "new", "rest", "internal", "external");

    /** A node as the extractor sees it: people by email, teams by group key, everything else by name. */
    record Ref(EntityType type, String key, String name) {
    }

    record Fact(Ref source, Relation relation, Ref target, EvidenceKind kind, int passage, String snippet) {
        Fact {
            relation.check(source.type(), target.type());
        }
    }

    record Extraction(List<Fact> facts, Map<Ref, Set<String>> aliases, int unresolved) {
    }

    private final Directory directory;
    // project and service names the tenant already has (key → name), so plain mentions are recognized
    private final Map<String, String> knownProjects;
    private final Map<String, String> knownServices;

    Extractor(Directory directory, Map<String, String> knownProjects, Map<String, String> knownServices) {
        this.directory = directory;
        this.knownProjects = knownProjects;
        this.knownServices = knownServices;
    }

    private record Line(int passage, String section, String text) {
    }

    private record Role(Person person, EvidenceKind kind, int passage, String snippet) {
    }

    Extraction extract(GraphDocument doc, List<Passage> passages) {
        var lines = lines(passages);
        var aliases = new LinkedHashMap<Ref, Set<String>>();
        var facts = new ArrayList<Fact>();
        var subjects = subjects(doc, lines, aliases);
        String title = doc.title() == null ? "" : doc.title();
        String headline = snippet(title);
        int unresolved = 0;

        // people with a direct part in this document
        var roles = new ArrayList<Role>();
        boolean thread = isThread(doc);
        // a ticket's author is whoever filed it (the reporter); the work is the assignee's
        if (!thread && !isTicket(doc)) {
            unresolved += role(roles, metadata(doc, "author"), EvidenceKind.AUTHORED, 0, headline);
        }
        unresolved += role(roles, metadata(doc, "assignee"), EvidenceKind.ASSIGNED, 0, headline);
        unresolved += role(roles, metadata(doc, "reporter"), EvidenceKind.REPORTED, 0, headline);

        var ownerTeams = new LinkedHashMap<String, Line>();
        var decisions = new LinkedHashMap<String, Line>();
        var deciders = new ArrayList<Role>();
        var speakers = new LinkedHashMap<Person, List<Line>>();
        for (var line : lines) {
            String text = line.text();
            String section = line.section().toLowerCase(Locale.ROOT);
            Matcher m;
            if (section.startsWith("owner") && (m = LIST_ENTRY.matcher(text)).matches()) {
                owners(m.group(2), m.group(1), line, roles, ownerTeams);
            } else if ((m = OWNER_LINE.matcher(text)).matches()) {
                owners(m.group(1), "", line, roles, ownerTeams);
            }
            m = OWNED_BY.matcher(text);
            while (m.find()) {
                directory.team(m.group(1)).ifPresent(t -> ownerTeams.putIfAbsent(t.key(), line));
            }
            boolean inDecision = section.startsWith("decision");
            if ((m = DECISION_LINE.matcher(text)).matches()) {
                decisions.putIfAbsent(decisionName(m.group(1)), line);
            } else if (inDecision && !text.isBlank() && decisions.values().stream().noneMatch(l -> l.passage() == line.passage()
                    && l.section().equals(line.section()))) {
                decisions.putIfAbsent(decisionName(text), line);
            }
            if ((m = DECIDED_BY.matcher(text)).matches()) {
                for (String name : m.group(1).split(",|\\band\\b")) {
                    directory.resolve(name).ifPresent(p -> deciders.add(new Role(p, EvidenceKind.DECIDED, line.passage(),
                            snippet(text))));
                }
            } else if (inDecision) {
                directory.mentions(text).forEach(x -> deciders.add(new Role(x.person(), EvidenceKind.DECIDED,
                        line.passage(), snippet(text))));
            }
            if ((m = KAYZEN_SPEAKER.matcher(text)).matches() || (m = SLACK_SPEAKER.matcher(text)).matches()) {
                var who = directory.resolve(m.group(1));
                if (who.isPresent()) {
                    speakers.computeIfAbsent(who.get(), k -> new ArrayList<>()).add(new Line(line.passage(), line.section(),
                            m.group(2)));
                } else if (thread) {
                    unresolved++;
                }
            }
        }

        // what the document is about
        var terms = new LinkedHashMap<Ref, Line>();
        for (var line : lines) {
            for (var match : Vocabulary.find(line.text())) {
                terms.putIfAbsent(new Ref(match.term().type(), Keys.of(match.term().name()), match.term().name()), line);
            }
        }
        for (var title2 : Vocabulary.find(title)) {
            terms.putIfAbsent(new Ref(title2.term().type(), Keys.of(title2.term().name()), title2.term().name()),
                    new Line(0, "", title));
        }

        for (var subject : subjects) {
            for (var r : roles) {
                facts.add(new Fact(person(r.person()), r.kind() == EvidenceKind.OWNER ? Relation.OWNS : Relation.WORKED_ON,
                        subject, r.kind(), r.passage(), r.snippet()));
            }
            ownerTeams.forEach((key, line) -> directory.team(key).ifPresent(t -> facts.add(new Fact(subject,
                    Relation.OWNED_BY, new Ref(EntityType.TEAM, t.key(), t.name()), EvidenceKind.OWNER, line.passage(),
                    snippet(line.text())))));
            speakers.forEach((p, said) -> facts.add(new Fact(person(p), Relation.WORKED_ON, subject,
                    EvidenceKind.PARTICIPATED, said.getFirst().passage(), snippet(said.getFirst().text()))));
            // what a thread's people say is theirs (DISCUSSED below); a passing remark ("one day we could
            // run this on Kubernetes") doesn't make the project use it
            if (!thread) {
                terms.forEach((term, line) -> facts.add(new Fact(subject,
                        term.type() == EntityType.TECHNOLOGY ? Relation.USES : Relation.INVOLVES, term,
                        EvidenceKind.DESCRIBED, line.passage(), snippet(line.text()))));
            }
            decisions.forEach((name, line) -> facts.add(new Fact(new Ref(EntityType.DECISION, Keys.of(name), name),
                    Relation.AFFECTS, subject, EvidenceKind.DESCRIBED, line.passage(), snippet(line.text()))));
        }

        // experience with technologies and topics: from a direct role in the document, or a speaker's own lines
        for (var r : roles) {
            terms.forEach((term, line) -> facts.add(new Fact(person(r.person()), Relation.WORKED_WITH, term, r.kind(),
                    line.passage(), snippet(line.text()))));
        }
        speakers.forEach((p, said) -> {
            for (var line : said) {
                for (var match : Vocabulary.find(line.text())) {
                    facts.add(new Fact(person(p), Relation.DISCUSSED, new Ref(match.term().type(),
                            Keys.of(match.term().name()), match.term().name()), EvidenceKind.PARTICIPATED, line.passage(),
                            snippet(line.text())));
                }
            }
        });
        for (var d : deciders) {
            decisions.keySet().forEach(name -> facts.add(new Fact(person(d.person()), Relation.MADE,
                    new Ref(EntityType.DECISION, Keys.of(name), name), EvidenceKind.DECIDED, d.passage(), d.snippet())));
        }

        // everyone else the document names is mentioned, nothing more
        var involved = new LinkedHashSet<Person>();
        roles.forEach(r -> involved.add(r.person()));
        involved.addAll(speakers.keySet());
        deciders.forEach(d -> involved.add(d.person()));
        for (var line : lines) {
            var found = directory.mentions(line.text());
            unresolved += directory.unresolved(line.text(), found);
            for (var x : found) {
                if (involved.add(x.person())) {
                    for (var subject : subjects) {
                        facts.add(new Fact(person(x.person()), Relation.MENTIONED, subject, EvidenceKind.MENTIONED,
                                line.passage(), snippet(line.text())));
                    }
                }
            }
        }
        return new Extraction(dedupe(facts), aliases, unresolved);
    }

    // ---- subjects --------------------------------------------------------------------------

    private List<Ref> subjects(GraphDocument doc, List<Line> lines, Map<Ref, Set<String>> aliases) {
        var out = new LinkedHashMap<String, Ref>();
        String project = metadata(doc, "project");
        if (project != null && !PROJECT_KEY.matcher(project).matches()) {
            add(out, aliases, project(project), project);
            // "ATLAS-12" in a Project Atlas ticket teaches that ATLAS is Atlas's key
            String key = metadata(doc, "key");
            if (key != null && key.contains("-")) {
                aliases.get(out.values().iterator().next()).add(key.substring(0, key.indexOf('-')));
            }
        } else if (project != null && knownProjects.containsKey(Keys.project(project))) {
            add(out, aliases, project(knownProjects.get(Keys.project(project))), project);
        }
        String service = metadata(doc, "service");
        if (service != null) {
            add(out, aliases, new Ref(EntityType.SERVICE, Keys.of(service), service.strip()), service);
        }
        for (String field : List.of("channel", "channelName")) {
            String channel = metadata(doc, field);
            if (channel != null && channel.toLowerCase(Locale.ROOT).startsWith("project-")) {
                String name = channel.substring("project-".length()).replace('-', ' ');
                add(out, aliases, project(knownProjects.getOrDefault(Keys.project(name), "Project " + titleCase(name))),
                        "#" + channel);
            }
        }
        String title = doc.title() == null ? "" : doc.title();
        projectsIn(title).forEach((key, name) -> add(out, aliases, project(name), name));
        servicesIn(title).forEach((key, name) -> add(out, aliases, new Ref(EntityType.SERVICE, key, name), name));
        if (out.isEmpty()) {
            // no declared subject: a project the text keeps returning to
            var counts = new LinkedHashMap<String, Integer>();
            var names = new LinkedHashMap<String, String>();
            for (var line : lines) {
                projectsIn(line.text()).forEach((key, name) -> {
                    counts.merge(key, 1, Integer::sum);
                    names.putIfAbsent(key, name);
                });
            }
            counts.forEach((key, n) -> {
                if (n >= 2 || counts.size() == 1) {
                    add(out, aliases, project(names.get(key)), names.get(key));
                }
            });
        }
        return List.copyOf(out.values());
    }

    private Ref project(String name) {
        String key = Keys.project(name);
        String known = knownProjects.get(key);
        return new Ref(EntityType.PROJECT, key, known != null ? known : name.strip());
    }

    private static void add(Map<String, Ref> out, Map<Ref, Set<String>> aliases, Ref ref, String alias) {
        out.putIfAbsent(ref.type() + ":" + ref.key(), ref);
        aliases.computeIfAbsent(out.get(ref.type() + ":" + ref.key()), k -> new LinkedHashSet<>()).add(alias.strip());
    }

    private Map<String, String> projectsIn(String text) {
        var out = new LinkedHashMap<String, String>();
        Matcher m = PROJECT_PHRASE.matcher(text);
        while (m.find()) {
            out.putIfAbsent(Keys.project(m.group(1)), "Project " + m.group(1));
        }
        String lower = text.toLowerCase(Locale.ROOT);
        knownProjects.forEach((key, name) -> {
            if (key.length() >= 4 && containsWord(lower, name.toLowerCase(Locale.ROOT))) {
                out.putIfAbsent(key, name);
            }
        });
        return out;
    }

    private Map<String, String> servicesIn(String text) {
        var out = new LinkedHashMap<String, String>();
        Matcher m = SERVICE_PHRASE.matcher(text);
        while (m.find()) {
            String name = m.group(1) + " " + m.group(2);
            String first = m.group(1).split(" ")[0].toLowerCase(Locale.ROOT);
            if (!NOT_SERVICES.contains(first) && !knownProjects.containsKey(Keys.project(name))) {
                out.putIfAbsent(Keys.of(name), name);
            }
        }
        String lower = text.toLowerCase(Locale.ROOT);
        knownServices.forEach((key, name) -> {
            if (containsWord(lower, name.toLowerCase(Locale.ROOT))) {
                out.putIfAbsent(key, name);
            }
        });
        return out;
    }

    // ---- people ----------------------------------------------------------------------------

    // returns 1 if the field names someone the directory can't pin down
    private int role(List<Role> roles, String who, EvidenceKind kind, int passage, String snippet) {
        if (who == null) {
            return 0;
        }
        var p = directory.resolve(who);
        p.ifPresent(person -> roles.add(new Role(person, kind, passage, snippet)));
        return p.isPresent() ? 0 : 1;
    }

    private void owners(String names, String role, Line line, List<Role> roles, Map<String, Line> teams) {
        for (String name : names.split(",|\\band\\b|/")) {
            var p = directory.resolve(name);
            if (p.isPresent()) {
                roles.add(new Role(p.get(), EvidenceKind.OWNER, line.passage(), snippet(line.text())));
                continue;
            }
            var team = directory.team(name.replaceAll("(?i)\\bteam\\b", "").strip());
            if (team.isEmpty() && role.toLowerCase(Locale.ROOT).contains("team")) {
                team = directory.team(role.replaceAll("(?i)\\bteam\\b", "").strip());
            }
            team.ifPresent(t -> teams.putIfAbsent(t.key(), line));
        }
    }

    private static Ref person(Person p) {
        return new Ref(EntityType.PERSON, p.key(), p.entry().displayName());
    }

    // ---- text ------------------------------------------------------------------------------

    private static List<Line> lines(List<Passage> passages) {
        var out = new ArrayList<Line>();
        for (var p : passages) {
            String section = lastSegment(p.heading());
            for (String raw : p.content().split("\n")) {
                String text = raw.strip();
                Matcher h = HEADING.matcher(text);
                if (h.matches()) {
                    section = h.group(1);
                    continue;
                }
                if (BARE_HEADING.matcher(text).matches() && text.split(" ").length <= 5) {
                    section = text;
                    continue;
                }
                if (!text.isEmpty()) {
                    out.add(new Line(p.ordinal(), section, text));
                }
            }
        }
        return out;
    }

    private static String lastSegment(String heading) {
        if (heading == null) {
            return "";
        }
        int at = heading.lastIndexOf(" > ");
        return (at >= 0 ? heading.substring(at + 3) : heading).strip();
    }

    private static boolean isThread(GraphDocument doc) {
        String type = doc.docType() == null ? "" : doc.docType().toLowerCase(Locale.ROOT);
        return type.contains("thread") || type.contains("chat") || type.contains("message") || "slack".equals(doc.source());
    }

    private static boolean isTicket(GraphDocument doc) {
        String type = doc.docType() == null ? "" : doc.docType().toLowerCase(Locale.ROOT);
        return type.contains("ticket") || type.contains("issue") || "jira".equals(doc.source());
    }

    private static String metadata(GraphDocument doc, String field) {
        Object v = doc.metadata().get(field);
        return v instanceof String s && !s.isBlank() ? s.strip() : null;
    }

    static String decisionName(String text) {
        String s = text.replaceFirst("^[-*]\\s*", "").replace("**", "").strip();
        int end = s.indexOf(". ");
        if (end > 0) {
            s = s.substring(0, end + 1);
        }
        return s.length() > 140 ? s.substring(0, 137) + "..." : s;
    }

    static String snippet(String text) {
        String s = text.replaceAll("\\s+", " ").strip();
        return s.length() > 300 ? s.substring(0, 297) + "..." : s;
    }

    private static String titleCase(String s) {
        var out = new StringBuilder();
        for (String w : s.strip().split("\\s+")) {
            if (!w.isEmpty()) {
                out.append(out.isEmpty() ? "" : " ").append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
            }
        }
        return out.toString();
    }

    private static boolean containsWord(String text, String word) {
        int at = text.indexOf(word);
        while (at >= 0) {
            int end = at + word.length();
            if ((at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1)))
                    && (end >= text.length() || !Character.isLetterOrDigit(text.charAt(end)))) {
                return true;
            }
            at = text.indexOf(word, at + 1);
        }
        return false;
    }

    private static List<Fact> dedupe(List<Fact> facts) {
        var seen = new LinkedHashMap<String, Fact>();
        for (var f : facts) {
            seen.putIfAbsent(f.source() + "|" + f.relation() + "|" + f.target() + "|" + f.kind() + "|" + f.passage()
                    + "|" + f.snippet(), f);
        }
        return List.copyOf(seen.values());
    }
}
