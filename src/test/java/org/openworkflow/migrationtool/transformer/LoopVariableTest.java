package org.openworkflow.migrationtool.transformer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** The forEach loop-variable rewrite must change loop-variable reads and nothing else. */
class LoopVariableTest {

    private static String rw(String expr, String name) {
        return LoopVariable.rewrite(expr, name, new LoopVariable.Count());
    }

    @Test
    void rewritesAReadOfTheLoopVariable() {
        assertEquals("${ $item }", rw("${ .item }", "item"));
        assertEquals("${ $item.id }", rw("${ .item.id }", "item"));
        assertEquals("${ $item[0] }", rw("${ .item[0] }", "item"));
        assertEquals("${ $tx >= 5 }", rw("${ .tx >= 5 }", "tx"));
    }

    @Test
    void rewritesEveryOccurrence() {
        LoopVariable.Count count = new LoopVariable.Count();
        assertEquals("${ $i + $i }", LoopVariable.rewrite("${ .i + .i }", "i", count));
        assertEquals(2, count.value);
    }

    @Test
    void rewritesAfterOperatorsAndBrackets() {
        assertEquals("${ ($item) }", rw("${ (.item) }", "item"));
        assertEquals("${ [$item, 1] }", rw("${ [.item, 1] }", "item"));
        assertEquals("${ {a: $item} }", rw("${ {a: .item} }", "item"));
        assertEquals("${ $item | .x }", rw("${ .item | .x }", "item"));
    }

    @Test
    void leavesAFieldAccessOnSomethingElseAlone() {
        assertEquals("${ .order.item }", rw("${ .order.item }", "item"));
        assertEquals("${ .a[0].item }", rw("${ .a[0].item }", "item"));
        assertEquals("${ (.a).item }", rw("${ (.a).item }", "item"));
        assertEquals("${ $other.item }", rw("${ $other.item }", "item"));
        assertEquals("${ .x[\"y\"].item }", rw("${ .x[\"y\"].item }", "item"));
    }

    @Test
    void doesNotMatchALongerFieldName() {
        assertEquals("${ .items }", rw("${ .items }", "item"));
        assertEquals("${ .item_count }", rw("${ .item_count }", "item"));
        assertEquals("${ .item2 }", rw("${ .item2 }", "item"));
        assertEquals("${ .myitem }", rw("${ .myitem }", "item"));
    }

    @Test
    void leavesStringLiteralsAlone() {
        assertEquals("${ \"value .item here\" }", rw("${ \"value .item here\" }", "item"));
        assertEquals("${ \"a \\\" .item\" + $item }", rw("${ \"a \\\" .item\" + .item }", "item"));
    }

    @Test
    void onlyRewritesRuntimeExpressions() {
        LoopVariable.Count count = new LoopVariable.Count();
        assertEquals("plain .item text", LoopVariable.rewrite("plain .item text", "item", count));
        assertEquals(0, count.value);
    }

    @Test
    void rewritesNestedArgumentStructures() throws Exception {
        JsonNode in = new ObjectMapper().readTree(
                "{\"a\":\"${ .item }\",\"b\":{\"c\":[\"${ .item.x }\",\"keep\"]},\"n\":1}");
        LoopVariable.Count count = new LoopVariable.Count();
        JsonNode out = LoopVariable.rewrite(in, "item", count);
        assertEquals("${ $item }", out.get("a").asText());
        assertEquals("${ $item.x }", out.get("b").get("c").get(0).asText());
        assertEquals("keep", out.get("b").get("c").get(1).asText());
        assertEquals(1, out.get("n").asInt());
        assertEquals(2, count.value);
        assertEquals("${ .item }", in.get("a").asText(), "the input must not be modified");
    }

    @Test
    void reducesAnIterationParamToAnIdentifier() {
        assertEquals("tx", LoopVariable.identifier("${ .tx }"));
        assertEquals("tx", LoopVariable.identifier(".tx"));
        assertEquals("tx", LoopVariable.identifier("$tx"));
        assertEquals("singlemessage", LoopVariable.identifier("singlemessage"));
        assertNull(LoopVariable.identifier("${ .a.b }"));
        assertNull(LoopVariable.identifier("two words"));
        assertNull(LoopVariable.identifier(null));
    }
}
