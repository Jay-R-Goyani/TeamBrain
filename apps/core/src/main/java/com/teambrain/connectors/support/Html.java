package com.teambrain.connectors.support;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Confluence storage format / HTML to readable plain text. Not a full HTML parser, just enough
// to keep the words and line structure.
public final class Html {

    private static final Pattern BLOCK = Pattern.compile("(?i)</?(p|div|br|li|tr|h[1-6]|ul|ol|table|blockquote|pre)[^>]*>");
    private static final Pattern TAG = Pattern.compile("<[^>]+>");
    private static final Pattern ENTITY = Pattern.compile("&(#\\d+|#x[0-9a-fA-F]+|[a-zA-Z]+);");
    private static final Map<String, String> NAMED = Map.of("amp", "&", "lt", "<", "gt", ">", "quot", "\"",
            "apos", "'", "nbsp", " ");

    private Html() {
    }

    public static String toText(String html) {
        String s = BLOCK.matcher(html).replaceAll("\n");
        s = TAG.matcher(s).replaceAll("");
        s = ENTITY.matcher(s).replaceAll(m -> Matcher.quoteReplacement(decode(m.group(1))));
        return s.replaceAll("[ \\t]+\n", "\n").replaceAll("\n{3,}", "\n\n").strip();
    }

    private static String decode(String e) {
        try {
            if (e.startsWith("#x")) {
                return Character.toString(Integer.parseInt(e.substring(2), 16));
            }
            if (e.startsWith("#")) {
                return Character.toString(Integer.parseInt(e.substring(1)));
            }
        } catch (IllegalArgumentException ignored) {
            return "";
        }
        return NAMED.getOrDefault(e, "&" + e + ";");
    }
}
