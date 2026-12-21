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
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Behavioural check of the forEach migration: inside the loop, the iteration variable must carry
 * the current item and an action {@code condition} must select what runs.
 *
 * <p>The migrated {@code call} tasks cannot be executed without a service, so each is replaced by a
 * {@code set} task with the same {@code with} arguments and {@code if}, produced by the CLI. This
 * tests the generated expressions on SDK 8; it does not test the call itself.
 */
@Tag("sdk8")
class ForEachScenarioTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private static final String HEADER = String.join("\n",
            "id: wf", "version: '1.0'", "specVersion: '0.8'", "name: Wf", "start: Loop",
            "functions:",
            "- name: Small", "  operation: http://api.example.org/a.json#small",
            "- name: Large", "  operation: http://api.example.org/a.json#large",
            "states:", "- name: Loop", "  type: foreach");

    /** Migrates the 0.8 workflow, swaps calls for sets, runs on SDK 8 and returns the output. */
    private JsonNode run(String forEachBody, String inputJson) throws Exception {
        Path in = Files.writeString(dir.resolve("wf.yaml"), HEADER + "\n" + forEachBody + "\n", StandardCharsets.UTF_8);
        Path out = MigratedWorkflows.migrate(in, dir);
        JsonNode migrated = new YAMLMapper().readTree(Files.readString(out));

        // replace every call task by a set task carrying the same with: and if:
        swapCallsForSets(migrated);
        Path f = Files.writeString(dir.resolve("runnable.json"), JSON.writeValueAsString(migrated),
                StandardCharsets.UTF_8);

        try (WorkflowApplication app = WorkflowApplication.builder().build()) {
            var def = app.workflowDefinition(
                    WorkflowReader.readWorkflow(f, WorkflowFormat.JSON, WorkflowReader.validation()));
            var inst = def.instance(JSON.readValue(inputJson, Map.class));
            inst.start().get(10, TimeUnit.SECONDS);
            return JSON.readTree(JSON.writeValueAsString(inst.output().asJavaObject()));
        }
    }

    private static void swapCallsForSets(JsonNode node) {
        if (node.isObject()) {
            ObjectNode o = (ObjectNode) node;
            if (o.has("call")) {
                JsonNode with = o.get("with");
                o.remove("call");
                o.remove("with");
                o.remove("output"); // the merge of a call result is covered by DataFlowScenarioTest
                o.set("set", with == null ? JSON.createObjectNode() : with);
            }
            o.forEach(ForEachScenarioTest::swapCallsForSets);
        } else if (node.isArray()) {
            node.forEach(ForEachScenarioTest::swapCallsForSets);
        }
    }

    @Test
    void theActionSeesTheCurrentItemThroughTheLoopVariable() throws Exception {
        JsonNode out = run(String.join("\n",
                "  inputCollection: \"${ .items }\"",
                "  iterationParam: item",
                "  actions:",
                "  - functionRef:",
                "      refName: Small",
                "      arguments:",
                "        got: \"${ .item }\"",
                "        field: \"${ .item.id }\"",
                "  end: true"), "{\"items\":[{\"id\":1},{\"id\":2}]}");
        // a set task's output is its own value; the last iteration's item is {id: 2}
        assertEquals(2, out.path("field").asInt(), out.toString());
        assertEquals(2, out.path("got").path("id").asInt(), out.toString());
    }

    @Test
    void anIterationParamWrittenAsAnExpressionStillWorks() throws Exception {
        JsonNode out = run(String.join("\n",
                "  inputCollection: \"${ .nums }\"",
                "  iterationParam: \"${ .tx }\"",
                "  actions:",
                "  - functionRef:",
                "      refName: Small",
                "      arguments:",
                "        v: \"${ .tx }\"",
                "  end: true"), "{\"nums\":[3,7]}");
        assertEquals(7, out.path("v").asInt(), out.toString());
    }

    @Test
    void anActionConditionSelectsWhichActionRuns() throws Exception {
        String body = String.join("\n",
                "  inputCollection: \"${ .nums }\"",
                "  iterationParam: tx",
                "  actions:",
                "  - name: Large",
                "    functionRef:",
                "      refName: Large",
                "      arguments:",
                "        ran: large",
                "    condition: \"${ .tx >= 5 }\"",
                "  - name: Small",
                "    functionRef:",
                "      refName: Small",
                "      arguments:",
                "        ran: small",
                "    condition: \"${ .tx < 5 }\"",
                "  end: true");
        assertEquals("large", run(body, "{\"nums\":[7]}").path("ran").asText());
        assertEquals("small", run(body, "{\"nums\":[3]}").path("ran").asText());
    }

    @Test
    void theMigratedLoopDoesNotUseTheOldFieldStyleReference() throws Exception {
        Path in = Files.writeString(dir.resolve("wf2.yaml"), HEADER + "\n" + String.join("\n",
                "  inputCollection: \"${ .items }\"",
                "  iterationParam: item",
                "  actions:",
                "  - functionRef:",
                "      refName: Small",
                "      arguments:",
                "        got: \"${ .item }\"",
                "  end: true") + "\n", StandardCharsets.UTF_8);
        String migrated = Files.readString(MigratedWorkflows.migrate(in, dir));
        assertTrue(migrated.contains("$item"), migrated);
        assertTrue(!migrated.contains("${ .item }"), migrated);
    }
}
