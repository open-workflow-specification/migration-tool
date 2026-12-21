package org.openworkflow.migrationtool.transformer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * forEach loop variables.
 *
 * <p>In 0.8 the iteration parameter is a field of the data: with {@code iterationParam: item} the
 * actions read {@code .item}. In 1.0 the {@code for.each} name is a jq <em>variable</em>, so the same
 * value is {@code $item} and {@code .item} is {@code null} (verified on SDK 8). Expressions inside a
 * forEach state therefore have to be rewritten from {@code .item} to {@code $item}.
 *
 * <p>Only whole {@code ${ ... }} runtime expressions are rewritten, string literals inside them are
 * left alone, and a field access such as {@code .order.item} or {@code (.a).item} is not touched.
 */
final class LoopVariable {

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private LoopVariable() {}

    /** Number of rewrites made, collected while walking a structure. */
    static final class Count {
        int value;
    }

    /**
     * Reduce an {@code iterationParam} to a bare jq identifier. 0.8 examples sometimes write it as an
     * expression ({@code ${ .tx }}), which is not a valid {@code for.each} name.
     *
     * @return the identifier, or {@code null} if none can be derived
     */
    static String identifier(String iterationParam) {
        if (iterationParam == null) {
            return null;
        }
        String s = iterationParam.trim();
        if (s.startsWith("${") && s.endsWith("}")) {
            s = s.substring(2, s.length() - 1).trim();
        }
        if (s.startsWith(".") || s.startsWith("$")) {
            s = s.substring(1);
        }
        return IDENTIFIER.matcher(s).matches() ? s : null;
    }

    /** Rewrite {@code .name} to {@code $name} inside a {@code ${ }} expression string. */
    static String rewrite(String text, String name, Count count) {
        String trimmed = text.trim();
        if (!(trimmed.startsWith("${") && trimmed.endsWith("}"))) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        boolean inString = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                out.append(c);
                if (c == '\\' && i + 1 < text.length()) {
                    out.append(text.charAt(++i));
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
                continue;
            }
            if (c == '.' && isLoopVariableAt(text, i, name)) {
                out.append('$').append(name);
                i += name.length();
                count.value++;
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    private static boolean isLoopVariableAt(String s, int dot, String name) {
        if (!s.startsWith(name, dot + 1)) {
            return false;
        }
        int after = dot + 1 + name.length();
        if (after < s.length() && isIdentifierChar(s.charAt(after))) {
            return false;
        }
        if (dot == 0) {
            return true;
        }
        char before = s.charAt(dot - 1);
        // preceded by an identifier, `$`, `)`, `]`, `.` or a closing quote means this `.name` is a
        // field access on something else, not the start of a path from the current data
        return !(isIdentifierChar(before) || before == '$' || before == ')' || before == ']'
                || before == '.' || before == '"');
    }

    private static boolean isIdentifierChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /** Deep copy of {@code node} with every expression string rewritten. */
    static JsonNode rewrite(JsonNode node, String name, Count count) {
        if (node == null) {
            return null;
        }
        if (node.isTextual()) {
            return new TextNode(rewrite(node.asText(), name, count));
        }
        if (node.isObject()) {
            ObjectNode copy = ((ObjectNode) node).objectNode();
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                copy.set(e.getKey(), rewrite(e.getValue(), name, count));
            }
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = ((ArrayNode) node).arrayNode();
            node.forEach(child -> copy.add(rewrite(child, name, count)));
            return copy;
        }
        return node;
    }
}
