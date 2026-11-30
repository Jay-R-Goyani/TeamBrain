package com.teambrain.answers.internal;

import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * What the user sees while an answer streams: complete sentences only, each run through the same
 * injection checks as the final answer, with citation markers and model "thinking" removed. The
 * validated answer still replaces the draft at the end; this just keeps unchecked text (an
 * injected link, a half-sentence) from flashing up first.
 */
public final class DraftFilter {

    private static final Pattern MARKERS = Pattern.compile("\\[(S\\d{1,3}|#?\\d{1,3})(\\s*,\\s*S\\d{1,3})*]");
    private static final Pattern SENTENCE_END = Pattern.compile("[.!?](\\s|$)|\\n");

    private final List<String> flagged;
    private final Consumer<String> out;
    private final StringBuilder pending = new StringBuilder();
    private boolean thinking;

    public DraftFilter(List<String> flaggedInEvidence, Consumer<String> out) {
        this.flagged = flaggedInEvidence;
        this.out = out;
    }

    public void accept(String piece) {
        pending.append(piece);
        int end;
        while ((end = sentenceEnd()) >= 0) {
            emit(pending.substring(0, end));
            pending.delete(0, end);
        }
    }

    public void finish() {
        emit(pending.toString());
        pending.setLength(0);
    }

    private int sentenceEnd() {
        var m = SENTENCE_END.matcher(pending);
        return m.find() ? m.end() : -1;
    }

    private void emit(String sentence) {
        String s = sentence;
        if (s.contains("<think>")) {
            thinking = true;
        }
        if (thinking) {
            if (s.contains("</think>")) {
                thinking = false;
                s = s.substring(s.indexOf("</think>") + "</think>".length());
            } else {
                return;
            }
        }
        String visible = s;
        if (visible.isBlank() || InjectionGuard.suspicious(visible)
                || flagged.stream().anyMatch(f -> InjectionGuard.overlap(visible, f) >= 0.5)) {
            return;
        }
        // an uncited claim is likely to be removed by validation: don't flash it up first
        if (!MARKERS.matcher(visible).find() && !CitationValidator.mayStandUncited(visible)) {
            return;
        }
        out.accept(MARKERS.matcher(visible).replaceAll(""));
    }
}
