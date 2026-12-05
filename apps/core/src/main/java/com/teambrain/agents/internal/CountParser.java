package com.teambrain.agents.internal;

import com.teambrain.agents.internal.tools.Inputs.CountRequest;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Counting questions ("How many open high-priority tickets did the support team get last month?",
 * "Breakdown of tickets by status") as a {@link CountRequest}: rules over the request text, like the
 * planner. Words it doesn't understand don't become filters; a topic after "about"/"related to" must
 * occur in the documents.
 */
final class CountParser {

    private static final Pattern ASKS = Pattern.compile("(?i)\\b(how many|number of|count (?:of|the|all|my|our)?|"
            + "total (?:number )?of|breakdown of|break down|tally of)\\b|^\\s*count\\b");
    private static final Pattern BREAKDOWN = Pattern.compile("(?i)\\b(?:by|per|for each|grouped by|broken down by)\\s+"
            + "(status|state|priority|priorities|team|teams|project|projects|assignee|assignees|owner|author|type|types|"
            + "issue type|source|sources|tool)\\b");
    // what is being counted (without one of these it's not a document count: "how many people know Kafka?")
    private static final Map<Pattern, List<String>> KINDS = new LinkedHashMap<>();

    static {
        KINDS.put(Pattern.compile("(?i)\\b(tickets?|issues?|bugs?|tasks?|stories|requests?)\\b"), List.of("ticket", "issue"));
        KINDS.put(Pattern.compile("(?i)\\b(polic(?:y|ies))\\b"), List.of("policy"));
        KINDS.put(Pattern.compile("(?i)\\b(meeting notes?|meetings?)\\b"), List.of("meeting_note"));
        KINDS.put(Pattern.compile("(?i)\\b(faqs?)\\b"), List.of("faq"));
        KINDS.put(Pattern.compile("(?i)\\b(how-?tos?|guides?)\\b"), List.of("how_to"));
        KINDS.put(Pattern.compile("(?i)\\b(reports?)\\b"), List.of("report"));
        KINDS.put(Pattern.compile("(?i)\\b(threads?|chats?|conversations?|slack messages?)\\b"),
                List.of("chat_thread", "slack_thread"));
        KINDS.put(Pattern.compile("(?i)\\b(technical docs?|design docs?|runbooks?)\\b"), List.of("technical_doc"));
        KINDS.put(Pattern.compile("(?i)\\b(documents?|docs|pages?|files?)\\b"), List.of());
    }

    private static final Map<Pattern, List<String>> STATUS = new LinkedHashMap<>();

    static {
        STATUS.put(Pattern.compile("(?i)\\b(unresolved|not (?:yet )?(?:done|closed|resolved)|still open|outstanding|pending)\\b"),
                List.of("open", "to do", "todo", "new", "backlog", "reopened", "in_progress", "in progress", "in review"));
        STATUS.put(Pattern.compile("(?i)\\b(in[ -]progress|being worked on|ongoing)\\b"),
                List.of("in_progress", "in progress", "in review"));
        STATUS.put(Pattern.compile("(?i)\\b(open|opened|to ?do|backlog)\\b"),
                List.of("open", "to do", "todo", "new", "backlog", "reopened"));
        STATUS.put(Pattern.compile("(?i)\\b(closed|resolved|done|fixed|completed|finished)\\b"),
                List.of("resolved", "closed", "done", "fixed", "completed"));
    }

    private static final Map<Pattern, List<String>> PRIORITY = new LinkedHashMap<>();

    static {
        PRIORITY.put(Pattern.compile("(?i)\\b(critical|blockers?|p0|sev ?0|sev ?1|urgent)\\b"),
                List.of("critical", "highest", "blocker", "urgent", "p0"));
        PRIORITY.put(Pattern.compile("(?i)\\b(high(?:est)?[ -]?priority|high|p1)\\b"), List.of("high", "highest", "p1"));
        PRIORITY.put(Pattern.compile("(?i)\\b(medium|normal|p2)\\b"), List.of("medium", "normal", "p2"));
        PRIORITY.put(Pattern.compile("(?i)\\b(low(?:est)?[ -]?priority|low|p3|p4)\\b"), List.of("low", "lowest", "p3", "p4"));
    }

    private static final Pattern TEAM = Pattern.compile("(?i)\\b(?:the\\s+)?([a-z][a-z0-9-]{1,40})\\s+team(?:'s)?\\b");
    private static final java.util.Set<String> TEAM_STOPWORDS = java.util.Set.of("which", "what", "each", "every", "per",
            "by", "for", "the", "a", "an", "my", "our", "that", "this", "any", "same", "other", "whole", "your", "their");
    private static final Pattern PROJECT = Pattern.compile("\\b(?:[Pp]roject|in)\\s+([A-Z][A-Z0-9]{1,9})\\b|\\b[Pp]roject\\s+"
            + "([A-Za-z][\\w-]{1,40})");
    private static final Pattern TOPIC = Pattern.compile("(?i)\\b(?:about|related to|regarding|mentioning|concerning|on the topic of|"
            + "that mention|which mention)\\s+(.+?)(?=\\s+(?:created|opened|filed|raised|reported|in the last|in the past|"
            + "were|was|are|is|have|has|had|got|do|did|does|that|which|with|still|currently|"
            + "last|this|since|before|after|by|per|from|for the|in 20\\d\\d)\\b|[?.!]|$)");
    private static final Pattern LAST_N = Pattern.compile("(?i)\\b(?:in the |over the |during the )?(?:last|past)\\s+(\\d{1,3})\\s+"
            + "(days?|weeks?|months?)\\b");
    private static final Pattern YEAR = Pattern.compile("\\b(?:in|during)\\s+(20\\d\\d)\\b");
    private static final Pattern SINCE_MONTH = Pattern.compile("(?i)\\bsince\\s+(january|february|march|april|may|june|july|"
            + "august|september|october|november|december)\\b");
    private static final Pattern IN_MONTH = Pattern.compile("(?i)\\bin\\s+(january|february|march|april|may|june|july|"
            + "august|september|october|november|december)(?:\\s+(20\\d\\d))?\\b");

    private CountParser() {
    }

    /** Whether the request asks for a count of documents (and of which kinds). */
    static boolean asksForCount(String request) {
        return ASKS.matcher(request).find() && kinds(request).isPresent()
                || BREAKDOWN.matcher(request).find() && kinds(request).isPresent()
                        && Pattern.compile("(?i)\\b(breakdown|break down|split|distribution|count|how many)\\b").matcher(request).find();
    }

    static CountRequest parse(String request, ZonedDateTime now) {
        String q = request.strip();
        var docTypes = kinds(q).orElse(List.of());
        var where = new LinkedHashMap<String, List<String>>();
        var words = new ArrayList<String>();

        first(STATUS, q).ifPresent(m -> {
            where.put("status", m.values());
            words.add(m.word().toLowerCase(Locale.ROOT));
        });
        first(PRIORITY, q).ifPresent(m -> {
            where.put("priority", m.values());
            String w = m.word().toLowerCase(Locale.ROOT);
            words.add(w.contains("priority") ? w : w + "-priority");
        });
        Matcher m = TEAM.matcher(q);
        while (m.find()) {
            String team = m.group(1).toLowerCase(Locale.ROOT);
            if (!TEAM_STOPWORDS.contains(team)) {
                where.put("team", List.of(team, "eng-" + team));
                break;
            }
        }
        if ((m = PROJECT.matcher(q)).find()) {
            String project = m.group(1) != null ? m.group(1) : m.group(2);
            where.put("project", List.of(project));
        }

        Instant after = null;
        Instant before = null;
        String when = null;
        var today = now.withZoneSameInstant(ZoneOffset.UTC).toLocalDate();
        String lower = q.toLowerCase(Locale.ROOT);
        Matcher n;
        if ((n = LAST_N.matcher(q)).find()) {
            int count = Integer.parseInt(n.group(1));
            String unit = n.group(2).toLowerCase(Locale.ROOT);
            var from = unit.startsWith("day") ? today.minusDays(count) : unit.startsWith("week") ? today.minusWeeks(count)
                    : today.minusMonths(count);
            after = start(from);
            when = "in the last " + count + " " + unit;
        } else if (lower.contains("today")) {
            after = start(today);
            when = "today";
        } else if (lower.contains("yesterday")) {
            after = start(today.minusDays(1));
            before = start(today);
            when = "yesterday";
        } else if (lower.contains("this week")) {
            after = start(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)));
            when = "this week";
        } else if (lower.contains("last week")) {
            var monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            after = start(monday.minusWeeks(1));
            before = start(monday);
            when = "last week";
        } else if (lower.contains("this month")) {
            after = start(today.withDayOfMonth(1));
            when = "this month";
        } else if (lower.contains("last month")) {
            after = start(today.withDayOfMonth(1).minusMonths(1));
            before = start(today.withDayOfMonth(1));
            when = "last month";
        } else if (lower.contains("this year")) {
            after = start(today.withDayOfYear(1));
            when = "this year";
        } else if (lower.contains("last year")) {
            after = start(today.withDayOfYear(1).minusYears(1));
            before = start(today.withDayOfYear(1));
            when = "last year";
        } else if ((n = YEAR.matcher(q)).find()) {
            int year = Integer.parseInt(n.group(1));
            after = start(LocalDate.of(year, 1, 1));
            before = start(LocalDate.of(year + 1, 1, 1));
            when = "in " + year;
        } else if ((n = SINCE_MONTH.matcher(q)).find()) {
            var month = Month.valueOf(n.group(1).toUpperCase(Locale.ROOT));
            var from = LocalDate.of(today.getYear(), month, 1);
            if (from.isAfter(today)) {
                from = from.minusYears(1);
            }
            after = start(from);
            when = "since " + from.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + from.getYear();
        } else if ((n = IN_MONTH.matcher(q)).find()) {
            var month = Month.valueOf(n.group(1).toUpperCase(Locale.ROOT));
            int year = n.group(2) != null ? Integer.parseInt(n.group(2)) : today.getYear();
            var from = LocalDate.of(year, month, 1);
            if (n.group(2) == null && from.isAfter(today)) {
                from = from.minusYears(1);
            }
            after = start(from);
            before = start(from.plusMonths(1));
            when = "in " + from.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + from.getYear();
        }

        String text = null;
        if ((n = TOPIC.matcher(q)).find()) {
            text = n.group(1).replaceAll("(?i)^(?:the|a|an)\\s+", "").strip();
            if (text.isEmpty() || text.length() > 200) {
                text = null;
            }
        }

        String groupBy = null;
        if ((n = BREAKDOWN.matcher(q)).find()) {
            String g = n.group(1).toLowerCase(Locale.ROOT);
            groupBy = g.startsWith("stat") ? "status" : g.startsWith("prior") ? "priority" : g.startsWith("team") ? "team"
                    : g.startsWith("project") ? "project" : g.startsWith("assignee") || g.equals("owner") ? "assignee"
                    : g.equals("author") ? "author" : g.startsWith("source") || g.equals("tool") ? "source" : "docType";
            if (groupBy.equals("docType") && docTypes.contains("ticket")) {
                groupBy = "issueType";
            }
        }

        return new CountRequest(docTypes, where, after, before, text, groupBy,
                describe(docTypes, words, where.get("team"), where.get("project"), when, text));
    }

    private record Hit(String word, List<String> values) {
    }

    private static Optional<Hit> first(Map<Pattern, List<String>> table, String q) {
        for (var e : table.entrySet()) {
            Matcher m = e.getKey().matcher(q);
            if (m.find()) {
                return Optional.of(new Hit(m.group(1), e.getValue()));
            }
        }
        return Optional.empty();
    }

    private static Optional<List<String>> kinds(String q) {
        for (var e : KINDS.entrySet()) {
            if (e.getKey().matcher(q).find()) {
                return Optional.of(e.getValue());
            }
        }
        return Optional.empty();
    }

    private static Instant start(LocalDate day) {
        return day.atStartOfDay().toInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.DAYS);
    }

    private static String describe(List<String> docTypes, List<String> words, List<String> team, List<String> project,
            String when, String text) {
        String noun = docTypes.contains("ticket") ? "tickets" : docTypes.contains("policy") ? "policies"
                : docTypes.contains("meeting_note") ? "meeting notes" : docTypes.contains("faq") ? "FAQs"
                : docTypes.contains("how_to") ? "how-to guides" : docTypes.contains("report") ? "reports"
                : docTypes.contains("chat_thread") ? "chat threads" : docTypes.contains("technical_doc") ? "technical documents"
                : "documents";
        var out = new StringBuilder(words.isEmpty() ? "" : String.join(", ", words) + " ").append(noun);
        if (team != null) {
            out.append(" of the ").append(team.getFirst()).append(" team");
        }
        if (project != null) {
            out.append(" in project ").append(project.getFirst());
        }
        if (text != null) {
            out.append(" about \"").append(text).append('"');
        }
        if (when != null) {
            out.append(docTypes.contains("ticket") ? " created " : " from ").append(when);
        }
        return out.toString();
    }
}
