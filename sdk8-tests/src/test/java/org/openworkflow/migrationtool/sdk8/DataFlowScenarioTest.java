package org.openworkflow.migrationtool.sdk8;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.openworkflow.sdk.api.WorkflowFormat;
import cloud.openworkflow.sdk.api.WorkflowReader;
import cloud.openworkflow.sdk.impl.WorkflowApplication;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Behavioural check of the 0.8 data-flow migration: a later task must still see data produced
 * before an action, and the action's result must be merged the way 0.8 merges it.
 *
 * <p>The migrated {@code call} task cannot be executed without a real service, so the
 * {@code output.as} expression the CLI generated for it is lifted from the migrated document and
 * placed on a {@code set} task that stands in for the call result, with data chosen here. This
 * tests the generated expression and the filter mapping on SDK 8's jq; it does not test the call.
 */
@Tag("sdk8")
class DataFlowScenarioTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    /** Migrates a one-action 0.8 workflow and returns the generated {@code output.as} of the call task. */
    private String generatedOutputAs(String actionDataFilterYaml) throws Exception {
        Path in = Files.writeString(dir.resolve("wf.yaml"), String.join("\n",
                "id: wf",
                "version: '1.0'",
                "specVersion: '0.8'",
                "name: Wf",
                "start: Run",
                "functions:",
                "- name: Get",
                "  operation: http://api.example.org/a.json#get",
                "states:",
                "- name: Run",
                "  type: operation",
                "  actions:",
                "  - functionRef: { refName: Get }",
                actionDataFilterYaml,
                "  end: true",
                ""), StandardCharsets.UTF_8);
        Path out = MigratedWorkflows.migrate(in, dir);
        String found = findOutputAs(new YAMLMapper().readTree(Files.readString(out)));
        assertTrue(found != null, "the migrated call task has no output.as");
        return found;
    }

    private static String findOutputAs(JsonNode n) {
        JsonNode as = n.path("output").path("as");
        if (as.isString()) {
            return as.asString();
        }
        for (JsonNode child : n) {
            String r = findOutputAs(child);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    /**
     * Runs: step1 = a stand-in whose result is {@code result} and whose output.as is the generated
     * expression; step2 = returns the whole data it receives.
     */
    private JsonNode run(String outputAs, String resultJson, String inputJson) throws Exception {
        var doc = JSON.createObjectNode();
        doc.putObject("document").put("dsl", "1.0.0").put("namespace", "probe").put("name", "scenario")
                .put("version", "1.0.0");
        var steps = doc.putArray("do");
        var step1 = steps.addObject().putObject("step1");
        step1.set("set", JSON.readTree(resultJson));
        step1.putObject("output").put("as", outputAs);
        steps.addObject().putObject("step2").putObject("set").put("seen", "${ . }");
        Path f = Files.writeString(dir.resolve("scenario.json"), JSON.writeValueAsString(doc), StandardCharsets.UTF_8);

        try (WorkflowApplication app = WorkflowApplication.builder().build()) {
            var def = app.workflowDefinition(
                    WorkflowReader.readWorkflow(f, WorkflowFormat.JSON, WorkflowReader.validation()));
            var inst = def.instance(JSON.readValue(inputJson, Map.class));
            inst.start().get(10, TimeUnit.SECONDS);
            // normalise number types by a round trip through text
            return JSON.readTree(JSON.writeValueAsString(inst.output().asJavaObject())).path("seen");
        }
    }

    private void assertSeen(String actionDataFilter, String result, String input, String expected) throws Exception {
        JsonNode seen = run(generatedOutputAs(actionDataFilter), result, input);
        assertEquals(JSON.readTree(expected), seen);
    }

    @Test
    void noFilterMergesResultAndKeepsEarlierData() throws Exception {
        assertSeen("", "{\"greeting\":\"Hi\"}", "{\"person\":{\"name\":\"Ann\"}}",
                "{\"person\":{\"name\":\"Ann\"},\"greeting\":\"Hi\"}");
    }

    @Test
    void resultsSelectsPartOfTheResult() throws Exception {
        assertSeen("    actionDataFilter: { results: \"${ .greeting }\" }",
                "{\"greeting\":{\"text\":\"Hi\"},\"execInfo\":{\"ms\":10}}", "{\"keep\":1}",
                "{\"keep\":1,\"text\":\"Hi\"}");
    }

    @Test
    void toStateDataPlacesTheResultUnderThatElement() throws Exception {
        assertSeen("    actionDataFilter: { results: \"${ .greeting }\", toStateData: \"${ .greet }\" }",
                "{\"greeting\":{\"text\":\"Hi\"}}", "{\"person\":{\"name\":\"Ann\"}}",
                "{\"person\":{\"name\":\"Ann\"},\"greet\":{\"text\":\"Hi\"}}");
    }

    @Test
    void toStateDataMergesIntoAnExistingElement() throws Exception {
        assertSeen("    actionDataFilter: { toStateData: \"${ .customerInfo }\" }",
                "{\"address\":\"1 Main St\"}", "{\"customerInfo\":{\"name\":\"John\",\"age\":40},\"other\":true}",
                "{\"customerInfo\":{\"name\":\"John\",\"age\":40,\"address\":\"1 Main St\"},\"other\":true}");
    }

    @Test
    void bareJqPathInToStateDataIsAccepted() throws Exception {
        assertSeen("    actionDataFilter: { results: \".v\", toStateData: \".counts.current\" }",
                "{\"v\":7}", "{\"counts\":{\"old\":1}}", "{\"counts\":{\"old\":1,\"current\":7}}");
    }

    @Test
    void objectsMergeDeeplyAndTheNewValueWins() throws Exception {
        // the 0.8 specification's own example
        assertSeen("", "{\"customer\":{\"name\":\"John\",\"zip\":\"54321\"}}",
                "{\"customer\":{\"name\":\"John\",\"address\":\"1234 street\",\"zip\":\"12345\"}}",
                "{\"customer\":{\"name\":\"John\",\"address\":\"1234 street\",\"zip\":\"54321\"}}");
    }

    @Test
    void arraysConcatenateKeepingUniqueElements() throws Exception {
        // plain jq `*` would replace the array and lose 1
        assertSeen("", "{\"list\":[2,3]}", "{\"list\":[1,2]}", "{\"list\":[1,2,3]}");
    }

    @Test
    void useResultsFalseLeavesTheDataUnchanged() throws Exception {
        assertSeen("    actionDataFilter: { useResults: false }", "{\"greeting\":\"Hi\"}", "{\"keep\":1}",
                "{\"keep\":1}");
    }

    @Test
    void aResultThatSelectsNothingLeavesTheDataUnchanged() throws Exception {
        assertSeen("    actionDataFilter: { results: \"${ .missing }\" }", "{\"greeting\":\"Hi\"}", "{\"keep\":1}",
                "{\"keep\":1}");
        assertSeen("    actionDataFilter: { results: \"${ .missing }\", toStateData: \"${ .x }\" }",
                "{\"greeting\":\"Hi\"}", "{\"keep\":1}", "{\"keep\":1}");
    }


    // ---- stateDataFilter -> input.from / output.as, executed as migrated ------------------------

    /**
     * Migrates a one-state 0.8 workflow with a stateDataFilter and runs the migrated state task
     * on SDK 8. The state's inner call is swapped for a {@code set} that echoes what it received, so
     * the test sees what {@code input.from} delivered and what {@code output.as} returned.
     */
    private JsonNode runStateFilter(String stateDataFilter, String inputJson) throws Exception {
        Path in = Files.writeString(dir.resolve("sf.yaml"), String.join("\n",
                "id: sf", "version: '1.0'", "specVersion: '0.8'", "name: Sf", "start: Run",
                "functions:", "- name: Get", "  operation: http://api.example.org/a.json#get",
                "states:", "- name: Run", "  type: operation",
                "  stateDataFilter: " + stateDataFilter,
                "  actions:", "  - functionRef: { refName: Get }", "  end: true", ""), StandardCharsets.UTF_8);
        JsonNode migrated = new YAMLMapper().readTree(Files.readString(MigratedWorkflows.migrate(in, dir)));
        // the inner call becomes a set that echoes the data the state handed it
        var inner = (tools.jackson.databind.node.ObjectNode) migrated.path("do").get(0).path("Run").path("do").get(0)
                .path("Get");
        inner.remove("call");
        inner.remove("with");
        inner.remove("output");
        inner.putObject("set").put("received", "${ . }");
        Path f = Files.writeString(dir.resolve("sf.json"), JSON.writeValueAsString(migrated), StandardCharsets.UTF_8);
        try (WorkflowApplication app = WorkflowApplication.builder().build()) {
            var def = app.workflowDefinition(
                    WorkflowReader.readWorkflow(f, WorkflowFormat.JSON, WorkflowReader.validation()));
            var inst = def.instance(JSON.readValue(inputJson, Map.class));
            inst.start().get(10, TimeUnit.SECONDS);
            return JSON.readTree(JSON.writeValueAsString(inst.output().asJavaObject()));
        }
    }

    @Test
    void stateDataFilterInputSelectsWhatTheStateReceives() throws Exception {
        JsonNode out = runStateFilter("{ input: \"${ .person }\" }", "{\"person\":{\"name\":\"Ann\"},\"noise\":1}");
        assertEquals(JSON.readTree("{\"name\":\"Ann\"}"), out.path("received"), out.toString());
    }

    @Test
    void stateDataFilterOutputSelectsWhatTheStateReturns() throws Exception {
        JsonNode out = runStateFilter("{ output: \"${ .received.person }\" }", "{\"person\":\"Ann\",\"noise\":1}");
        assertEquals("Ann", out.asText(), out.toString());
    }

    @Test
    void stateDataFilterInputAndOutputTogether() throws Exception {
        JsonNode out = runStateFilter("{ input: \"${ .person }\", output: \"${ .received.name }\" }",
                "{\"person\":{\"name\":\"Ann\"},\"noise\":1}");
        assertEquals("Ann", out.asText(), out.toString());
    }

    @Test
    void useResultsFalseKeepsTheDataAsMigratedByTheCli() throws Exception {
        String as = generatedOutputAs("    actionDataFilter: { useResults: false }");
        assertEquals("${ $input }", as);
    }
}
