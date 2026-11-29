package com.teambrain.indexing.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cuts extracted text into retrieval-sized pieces.
 *
 * <ol>
 *   <li>Markdown headings ("#", "##", ...) split the text into sections; each chunk remembers its
 *       heading path ("Travel > Allowances"), so a chunk makes sense out of context.</li>
 *   <li>Paragraphs are packed into chunks up to the target size; a paragraph that's too long is
 *       split at sentence ends, and a sentence that's still too long at word boundaries.</li>
 *   <li>Each chunk after the first in a section starts with the last sentence(s) of the previous
 *       one (overlap), so an answer spanning the boundary is found in at least one chunk.</li>
 *   <li>Sections smaller than the minimum are merged into the next one, so short documents and
 *       heading-heavy pages don't turn into many tiny fragments.</li>
 * </ol>
 *
 * Deterministic: the same text always gives the same chunks and keys, so re-indexing an
 * unchanged document produces identical rows.
 */
public class Chunker {

    public record Chunk(int ordinal, String heading, String content, int start, int end) {
    }

    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?…])\\s+(?=[\\p{Lu}\\p{N}\"'(\\[])|\\n");

    private final int target;
    private final int max;
    private final int overlap;
    private final int min;

    public Chunker(int target, int max, int overlap, int min) {
        if (target <= 0 || max < target || overlap < 0 || overlap >= target || min < 0 || min > target) {
            throw new IllegalArgumentException("chunk sizes must satisfy 0 <= overlap < target <= max, min <= target");
        }
        this.target = target;
        this.max = max;
        this.overlap = overlap;
        this.min = min;
    }

    private record Section(String heading, String text, int start) {
    }

    public List<Chunk> chunk(String text) {
        var chunks = new ArrayList<Chunk>();
        if (text == null || text.isBlank()) {
            return chunks;
        }
        for (Section s : merge(sections(text))) {
            for (var piece : pack(s)) {
                chunks.add(new Chunk(chunks.size(), s.heading(), piece.text(), piece.start(), piece.end()));
            }
        }
        return chunks;
    }

    // headings start sections; the heading path tracks levels ("A > B > C"). A plain line scan,
    // not a regex: document text is untrusted and must not be able to make this slow.
    private List<Section> sections(String text) {
        var out = new ArrayList<Section>();
        var path = new String[6];
        int bodyStart = 0;
        String heading = null;
        int lineStart = 0;
        while (lineStart <= text.length()) {
            int lineEnd = text.indexOf('\n', lineStart);
            if (lineEnd < 0) {
                lineEnd = text.length();
            }
            int level = headingLevel(text, lineStart, lineEnd);
            if (level > 0) {
                String title = headingText(text, lineStart + level, lineEnd);
                if (!title.isEmpty()) {
                    add(out, heading, text, bodyStart, lineStart);
                    path[level - 1] = title;
                    for (int i = level; i < path.length; i++) {
                        path[i] = null;
                    }
                    heading = joinPath(path);
                    bodyStart = lineEnd;
                }
            }
            lineStart = lineEnd + 1;
        }
        add(out, heading, text, bodyStart, text.length());
        return out;
    }

    // 1-6 '#' followed by a space or tab; 0 if the line isn't a heading
    private static int headingLevel(String text, int from, int to) {
        int n = 0;
        while (from + n < to && text.charAt(from + n) == '#' && n < 7) {
            n++;
        }
        if (n == 0 || n > 6 || from + n >= to) {
            return 0;
        }
        char next = text.charAt(from + n);
        return next == ' ' || next == '\t' ? n : 0;
    }

    // the heading's text without surrounding spaces or closing '#'s
    private static String headingText(String text, int from, int to) {
        int end = to;
        while (end > from && (Character.isWhitespace(text.charAt(end - 1)) || text.charAt(end - 1) == '#')) {
            end--;
        }
        int start = from;
        while (start < end && Character.isWhitespace(text.charAt(start))) {
            start++;
        }
        return text.substring(start, end);
    }

    private static void add(List<Section> out, String heading, String text, int from, int to) {
        String body = text.substring(from, to);
        int lead = body.length() - body.stripLeading().length();
        if (!body.isBlank()) {
            out.add(new Section(heading, body.strip(), from + lead));
        }
    }

    private static String joinPath(String[] path) {
        var parts = new ArrayList<String>();
        for (String p : path) {
            if (p != null) {
                parts.add(p);
            }
        }
        return String.join(" > ", parts);
    }

    // small sections are joined with the following one (their headings go into the text)
    private List<Section> merge(List<Section> sections) {
        var out = new ArrayList<Section>();
        Section pending = null;
        for (Section s : sections) {
            if (pending == null) {
                pending = s;
            } else if (pending.text().length() < min && pending.text().length() + s.text().length() <= target) {
                String joined = pending.text() + "\n\n" + (s.heading() == null ? "" : lastPart(s.heading()) + "\n") + s.text();
                pending = new Section(pending.heading() != null ? pending.heading() : s.heading(), joined, pending.start());
            } else {
                out.add(pending);
                pending = s;
            }
        }
        if (pending != null) {
            out.add(pending);
        }
        return out;
    }

    private static String lastPart(String heading) {
        int i = heading.lastIndexOf(" > ");
        return i < 0 ? heading : heading.substring(i + 3);
    }

    private record Piece(String text, int start, int end) {
    }

    private List<Piece> pack(Section s) {
        var units = units(s.text());
        var out = new ArrayList<Piece>();
        var current = new StringBuilder();
        int currentStart = -1;
        int currentEnd = 0;
        String carry = "";
        for (var u : units) {
            if (current.length() > 0 && current.length() + 1 + u.text().length() > target) {
                out.add(new Piece(current.toString().strip(), s.start() + currentStart, s.start() + currentEnd));
                carry = tail(current.toString());
                current = new StringBuilder(carry);
                currentStart = -1;
            }
            if (current.length() > 0) {
                current.append(u.paragraphBreak() ? "\n\n" : " ");
            }
            current.append(u.text());
            if (currentStart < 0) {
                currentStart = u.start();
            }
            currentEnd = u.end();
        }
        if (!current.toString().isBlank() && !current.toString().equals(carry)) {
            out.add(new Piece(current.toString().strip(), s.start() + Math.max(currentStart, 0), s.start() + currentEnd));
        }
        // a tiny last piece goes onto the previous one when that stays under the hard limit
        if (out.size() > 1) {
            Piece last = out.getLast();
            Piece prev = out.get(out.size() - 2);
            if (last.text().length() < min && prev.text().length() + last.text().length() + 1 <= max) {
                out.set(out.size() - 2, new Piece(prev.text() + " " + stripCarry(last.text(), prev.text()), prev.start(), last.end()));
                out.removeLast();
            }
        }
        return out;
    }

    private static String stripCarry(String text, String previous) {
        for (int len = Math.min(text.length(), previous.length()); len > 0; len--) {
            if (previous.endsWith(text.substring(0, len))) {
                return text.substring(len).strip();
            }
        }
        return text;
    }

    private record Unit(String text, int start, int end, boolean paragraphBreak) {
    }

    // paragraphs, or sentences/word runs of paragraphs longer than the target
    private List<Unit> units(String text) {
        var out = new ArrayList<Unit>();
        int pos = 0;
        for (String para : text.split("\\n\\s*\\n")) {
            int start = text.indexOf(para, pos);
            pos = start + para.length();
            if (para.isBlank()) {
                continue;
            }
            boolean first = true;
            for (var piece : para.length() <= target ? List.of(new int[] {0, para.length()}) : sentences(para)) {
                String t = para.substring(piece[0], piece[1]).strip();
                if (!t.isEmpty()) {
                    out.add(new Unit(t, start + piece[0], start + piece[1], first));
                    first = false;
                }
            }
        }
        return out;
    }

    private List<int[]> sentences(String para) {
        var out = new ArrayList<int[]>();
        Matcher m = SENTENCE_END.matcher(para);
        int from = 0;
        while (m.find()) {
            addBounded(out, para, from, m.start());
            from = m.end();
        }
        addBounded(out, para, from, para.length());
        return out;
    }

    // hard split at a word boundary when a "sentence" is longer than the maximum
    private void addBounded(List<int[]> out, String para, int from, int to) {
        while (to - from > max) {
            int cut = para.lastIndexOf(' ', from + max);
            if (cut <= from) {
                cut = from + max;
            }
            out.add(new int[] {from, cut});
            from = cut;
        }
        if (to > from) {
            out.add(new int[] {from, to});
        }
    }

    // the last sentence(s) of a chunk, up to the overlap size
    private String tail(String chunk) {
        if (overlap == 0) {
            return "";
        }
        String t = chunk.strip();
        if (t.length() <= overlap) {
            return "";
        }
        int cut = t.length() - overlap;
        Matcher m = SENTENCE_END.matcher(t);
        int best = -1;
        while (m.find()) {
            if (m.end() >= cut) {
                best = m.end();
                break;
            }
        }
        if (best < 0) {
            int space = t.indexOf(' ', cut);
            best = space < 0 ? t.length() : space + 1;
        }
        return t.substring(best).strip();
    }

    /**
     * The line embedded in front of a chunk's text: the document's title and where in it the chunk
     * sits ("Leave Policy > Parental leave"). A chunk alone often doesn't say what it's about ("26
     * weeks for the primary caregiver"); with this header it's found by questions about the document.
     */
    public static String contextHeader(String title, String heading) {
        String t = title == null ? "" : title.strip();
        String h = heading == null ? "" : heading.strip();
        if (h.isEmpty()) {
            return t;
        }
        // headings from a Markdown "# Title" already start with the title
        return t.isEmpty() || h.startsWith(t) ? h : t + " > " + h;
    }

    // Everything that goes into the embedding, and nothing else (not the version): an edit that leaves
    // a chunk unchanged keeps its key, so its vector is reused instead of computed again
    public static String key(UUID documentId, int ordinal, String heading, String content) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update((documentId + "|" + ordinal + "|" + (heading == null ? "" : heading) + "|")
                    .getBytes(StandardCharsets.UTF_8));
            digest.update(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
