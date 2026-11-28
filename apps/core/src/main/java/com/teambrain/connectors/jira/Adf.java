package com.teambrain.connectors.jira;

import tools.jackson.databind.JsonNode;

// Atlassian Document Format (Jira rich text) to plain text.
final class Adf {

    private Adf() {
    }

    static String toText(JsonNode node) {
        var out = new StringBuilder();
        walk(node, out);
        return out.toString().replaceAll("\n{3,}", "\n\n").strip();
    }

    private static void walk(JsonNode node, StringBuilder out) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return;
        }
        if (node.isString()) {
            out.append(node.asString());
            return;
        }
        String type = node.path("type").asString("");
        switch (type) {
            case "text" -> out.append(node.path("text").asString(""));
            case "hardBreak" -> out.append('\n');
            case "mention" -> out.append(node.path("attrs").path("text").asString(""));
            default -> {
            }
        }
        node.path("content").forEach(child -> walk(child, out));
        if (type.equals("paragraph") || type.equals("heading") || type.equals("listItem") || type.equals("codeBlock")) {
            out.append('\n');
        }
    }
}
