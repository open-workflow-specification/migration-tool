package org.openworkflow.migrationtool.sdk8;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.openworkflow.sdk.api.WorkflowFormat;
import cloud.openworkflow.sdk.api.WorkflowReader;
import cloud.openworkflow.sdk.impl.WorkflowApplication;
import io.cloudevents.core.builder.CloudEventBuilder;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Behavioural check of the event and callback state migration: the migrated workflow waits for a
 * CloudEvent that the test publishes in-process, then the data the workflow ends with is checked
 * against 0.8's rules (earlier data kept, event payload merged, only the matching actions run).
 *
 * <p>Everything stays local: the migrated {@code call} tasks are replaced by {@code set} tasks with
 * the same arguments (keeping their {@code output.as}), and events go through the SDK's in-memory
 * event bus. This tests the generated expressions and task structure on SDK 8; it does not test the
 * function calls themselves.
 */
@Tag("sdk8")
class EventScenarioTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private record Event(String type, String dataJson) {}

    private static final String HEADER = String.join("\n",
            "id: wf", "version: '1.0'", "specVersion: '0.8'", "name: Wf", "start: Seed",
            "events:",
            "- name: EvA", "  type: t.a", "  source: s",
            "- name: EvB", "  type: t.b", "  source: s",
            "functions:",
            "- name: Fa", "  operation: http://api.example.org/a.json#a",
            "- name: Fb", "  operation: http://api.example.org/a.json#b",
            "- name: Final", "  operation: http://api.example.org/a.json#final",
            "states:",
            "- name: Seed", "  type: inject", "  data: { keep: 1, nested: { a: 1 } }", "  transition: Wait");

    /** A last state that records what data it received. */
    private static final String FINAL = String.join("\n",
            "- name: Done", "  type: operation", "  actions:",
            "  - functionRef: { refName: Final, arguments: { sawAtEnd: \"${ . }\" } }",
            "  end: true");

    /** Migrates, swaps calls for sets, runs on SDK 8, publishes the events and returns the output. */
    private JsonNode run(String waitingStates, List<Event> events) throws Exception {
        Path in = Files.writeString(dir.resolve("wf.yaml"), HEADER + "\n" + waitingStates + "\n" + FINAL + "\n",
                StandardCharsets.UTF_8);
        Path out = MigratedWorkflows.migrate(in, dir);
        JsonNode migrated = new YAMLMapper().readTree(Files.readString(out));
        swapCallsForSets(migrated);
        Path f = Files.writeString(dir.resolve("runnable.json"), JSON.writeValueAsString(migrated),
                StandardCharsets.UTF_8);

        try (WorkflowApplication app = WorkflowApplication.builder().build()) {
            var def = app.workflowDefinition(
                    WorkflowReader.readWorkflow(f, WorkflowFormat.JSON, WorkflowReader.validation()));
            var inst = def.instance(Map.of("in", 1));
            var done = inst.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!"WAITING".equals(inst.status().toString()) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals("WAITING", inst.status().toString(), "the workflow never reached the wait");
            for (Event e : events) {
                var ce = CloudEventBuilder.v1().withId(e.type()).withType(e.type()).withSource(URI.create("urn:test"))
                        .withDataContentType("application/json")
                        .withData(e.dataJson().getBytes(StandardCharsets.UTF_8)).build();
                for (var p : app.eventPublishers()) {
                    p.publish(ce).get(5, TimeUnit.SECONDS);
                }
                Thread.sleep(150);
            }
            done.get(10, TimeUnit.SECONDS);
            return JSON.readTree(JSON.writeValueAsString(inst.output().asJavaObject()));
        }
    }

    /** Replaces each call task by a set task with the same arguments, keeping the task's output.as. */
    private static void swapCallsForSets(JsonNode node) {
        if (node.isObject()) {
            ObjectNode o = (ObjectNode) node;
            if (o.has("call")) {
                JsonNode with = o.get("with");
                o.remove("call");
                o.remove("with");
                o.set("set", with == null ? JSON.createObjectNode() : with);
            }
            o.forEach(EventScenarioTest::swapCallsForSets);
        } else if (node.isArray()) {
            node.forEach(EventScenarioTest::swapCallsForSets);
        }
    }

    // ---- event state ----------------------------------------------------------------------------

    private static final String TWO_GROUPS = String.join("\n",
            "- name: Wait", "  type: event", "  onEvents:",
            "  - eventRefs: [EvA]",
            "    eventDataFilter: { data: \"${ .v }\", toStateData: \"${ .fromA }\" }",
            "    actions:",
            "    - functionRef: { refName: Fa, arguments: { ranA: true, sawKeep: \"${ .keep }\" } }",
            "  - eventRefs: [EvB]",
            "    eventDataFilter: { data: \"${ .v }\", toStateData: \"${ .fromB }\" }",
            "    actions:",
            "    - functionRef: { refName: Fb, arguments: { ranB: true } }",
            "  transition: Done");

    @Test
    void onlyTheGroupOfTheReceivedEventRunsAndItsPayloadIsMerged() throws Exception {
        JsonNode out = run(TWO_GROUPS, List.of(new Event("t.a", "{\"v\":\"hello\"}")));
        JsonNode seen = out.path("sawAtEnd");
        assertEquals(1, seen.path("keep").asInt(), seen.toString());
        assertEquals("hello", seen.path("fromA").asString(), seen.toString());
        assertTrue(seen.path("ranA").asBoolean(), seen.toString());
        assertEquals(1, seen.path("sawKeep").asInt(), "the action saw earlier state data: " + seen);
        assertFalse(seen.has("ranB"), "the group of the other event must not run: " + seen);
        assertFalse(seen.has("fromB"), seen.toString());
    }

    @Test
    void theOtherEventSelectsTheOtherGroup() throws Exception {
        JsonNode seen = run(TWO_GROUPS, List.of(new Event("t.b", "{\"v\":\"bee\"}"))).path("sawAtEnd");
        assertTrue(seen.path("ranB").asBoolean(), seen.toString());
        assertEquals("bee", seen.path("fromB").asString(), seen.toString());
        assertFalse(seen.has("ranA"), seen.toString());
        assertEquals(1, seen.path("keep").asInt(), seen.toString());
    }

    @Test
    void theNestedStateDataSurvivesTheWait() throws Exception {
        JsonNode seen = run(TWO_GROUPS, List.of(new Event("t.a", "{\"v\":\"hello\"}"))).path("sawAtEnd");
        assertEquals(1, seen.path("nested").path("a").asInt(), seen.toString());
    }

    @Test
    void withoutAFilterThePayloadIsMergedIntoTheTopLevel() throws Exception {
        JsonNode seen = run(String.join("\n",
                "- name: Wait", "  type: event", "  onEvents:",
                "  - eventRefs: [EvA]",
                "    actions: []",
                "  transition: Done"), List.of(new Event("t.a", "{\"nested\":{\"b\":2},\"extra\":true}")))
                .path("sawAtEnd");
        assertEquals(1, seen.path("keep").asInt(), seen.toString());
        assertTrue(seen.path("extra").asBoolean(), seen.toString());
        // objects merge key by key
        assertEquals(1, seen.path("nested").path("a").asInt(), seen.toString());
        assertEquals(2, seen.path("nested").path("b").asInt(), seen.toString());
    }

    @Test
    void useDataFalseDoesNotMergeThePayload() throws Exception {
        JsonNode seen = run(String.join("\n",
                "- name: Wait", "  type: event", "  onEvents:",
                "  - eventRefs: [EvA]",
                "    eventDataFilter: { useData: false }",
                "    actions:",
                "    - functionRef: { refName: Fa, arguments: { ranA: true } }",
                "  transition: Done"), List.of(new Event("t.a", "{\"secret\":\"x\"}"))).path("sawAtEnd");
        assertTrue(seen.path("ranA").asBoolean(), seen.toString());
        assertFalse(seen.has("secret"), "payload must not be merged when useData is false: " + seen);
        assertEquals(1, seen.path("keep").asInt(), seen.toString());
    }

    @Test
    void exclusiveFalseWaitsForAllEventsAndRunsEveryGroup() throws Exception {
        JsonNode seen = run(String.join("\n",
                "- name: Wait", "  type: event", "  exclusive: false", "  onEvents:",
                "  - eventRefs: [EvA, EvB]",
                "    eventDataFilter: { data: \"${ .v }\", toStateData: \"${ .vals }\" }",
                "    actions:",
                "    - functionRef: { refName: Fa, arguments: { ranA: true } }",
                "  transition: Done"),
                List.of(new Event("t.a", "{\"v\":{\"a\":1}}"), new Event("t.b", "{\"v\":{\"b\":2}}")))
                .path("sawAtEnd");
        assertTrue(seen.path("ranA").asBoolean(), seen.toString());
        assertEquals(1, seen.path("vals").path("a").asInt(), seen.toString());
        assertEquals(2, seen.path("vals").path("b").asInt(), "both payloads merged: " + seen);
        assertEquals(1, seen.path("keep").asInt(), seen.toString());
    }

    @Test
    void stateDataFilterOutputSelectsWhatTheEventStateReturns() throws Exception {
        JsonNode out = run(String.join("\n",
                "- name: Wait", "  type: event", "  onEvents:",
                "  - eventRefs: [EvA]",
                "    eventDataFilter: { data: \"${ .v }\", toStateData: \"${ .fromA }\" }",
                "  stateDataFilter: { output: \"${ .fromA }\" }",
                "  transition: Done"), List.of(new Event("t.a", "{\"v\":\"hello\"}")));
        // the next state received only what the filter selected
        assertEquals("hello", out.path("sawAtEnd").asString(), out.toString());
    }

    // ---- callback state -------------------------------------------------------------------------

    private static final String CALLBACK = String.join("\n",
            "- name: Wait", "  type: callback",
            "  action: { functionRef: { refName: Fa, arguments: { requested: true } } }",
            "  eventRef: EvB",
            "  EVENTFILTER",
            "  transition: Done");

    private static String callbackWith(String eventFilterYaml) {
        return CALLBACK.replace("  EVENTFILTER", "  " + eventFilterYaml);
    }

    @Test
    void callbackKeepsDataRunsTheActionMergesThePayloadAndContinues() throws Exception {
        JsonNode seen = run(callbackWith("eventDataFilter: { data: \"${ .v }\", toStateData: \"${ .answer }\" }"),
                List.of(new Event("t.b", "{\"v\":42}"))).path("sawAtEnd");
        assertEquals(1, seen.path("keep").asInt(), "earlier data kept: " + seen);
        assertTrue(seen.path("requested").asBoolean(), "the action ran: " + seen);
        assertEquals(42, seen.path("answer").asInt(), "payload merged: " + seen);
    }

    @Test
    void callbackUseDataFalseDoesNotMergeThePayload() throws Exception {
        JsonNode out = run(callbackWith("eventDataFilter: { useData: false }"),
                List.of(new Event("t.b", "{\"v\":42}")));
        JsonNode seen = out.path("sawAtEnd");
        assertTrue(out.has("sawAtEnd"), "the state after the callback still ran: " + out);
        assertFalse(seen.has("v"), seen.toString());
        assertEquals(1, seen.path("keep").asInt(), seen.toString());
    }

    @Test
    void callbackIgnoresAnEventOfAnotherType() throws Exception {
        // a t.a event does not satisfy the callback (it waits for t.b); only the later t.b completes it
        JsonNode seen = run(callbackWith("eventDataFilter: { data: \"${ .v }\", toStateData: \"${ .answer }\" }"),
                List.of(new Event("t.a", "{\"v\":\"wrong\"}"), new Event("t.b", "{\"v\":\"right\"}")))
                .path("sawAtEnd");
        assertEquals("right", seen.path("answer").asString(), seen.toString());
    }
}
