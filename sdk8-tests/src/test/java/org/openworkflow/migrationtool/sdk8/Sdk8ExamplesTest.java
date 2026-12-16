package org.openworkflow.migrationtool.sdk8;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.DynamicContainer.dynamicContainer;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import cloud.openworkflow.sdk.api.WorkflowFormat;
import cloud.openworkflow.sdk.api.WorkflowReader;
import cloud.openworkflow.sdk.api.types.Workflow;
import cloud.openworkflow.sdk.impl.WorkflowApplication;
import cloud.openworkflow.sdk.impl.WorkflowDefinition;
import cloud.openworkflow.sdk.impl.WorkflowInstance;
import cloud.openworkflow.sdk.impl.WorkflowStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * Migrates every 0.8.x example with the built CLI and checks the 1.0 result on SDK 8.
 *
 * <p>Three stages per example, each a separate test so a failure points at the right layer:
 * <ol>
 *   <li><b>loads</b> - SDK 8 reads the document and validates it against its JSON schema;
 *   <li><b>builds</b> - SDK 8 creates a {@code WorkflowDefinition}, which resolves every task,
 *       function and expression up front;
 *   <li><b>runs</b> - an instance is started and must end {@code COMPLETED}, or be {@code WAITING}
 *       for an event (which proves it started and reached its first {@code listen}).
 * </ol>
 *
 * <p>Workflows that contain a {@code call} task are <em>skipped</em> (not passed) at the "runs"
 * stage: the examples point at placeholder hosts such as {@code http.myorg.io}, and the suite must
 * not make network calls. They are verified up to "builds", which already resolves every function.
 * A stage whose predecessor failed is likewise skipped, so one defect is reported once.
 *
 * <p>Known failures are listed in {@link KnownSdk8Issues} and asserted to still fail.
 */
@Tag("sdk8")
class Sdk8ExamplesTest {

    @TempDir
    static Path out;

    @TestFactory
    Stream<DynamicNode> migratedWorkflowsRunOnSdk8() {
        return MigratedWorkflows.inputs().stream().map(this::containerFor);
    }

    private DynamicNode containerFor(Path input) {
        String file = input.getFileName().toString();
        State s = new State();
        return dynamicContainer(file, List.of(
                stage(file, "migrates", () -> s.migrated = MigratedWorkflows.migrate(input, out)),
                stage(file, "loads on SDK 8", () -> {
                    s.workflow = WorkflowReader.readWorkflow(
                            requireNonNull(s.migrated, "migration"), WorkflowFormat.YAML, WorkflowReader.validation());
                }),
                stage(file, KnownSdk8Issues.BUILDS, () -> {
                    s.app = WorkflowApplication.builder().build();
                    s.definition = s.app.workflowDefinition(requireNonNull(s.workflow, "load"));
                }),
                stage(file, "runs", () -> {
                    try {
                        run(requireNonNull(s.definition, "build"), s.app, s.migrated);
                    } finally {
                        if (s.app != null) s.app.close();
                    }
                })));
    }

    /** Mutable hand-off between the stages of one example. */
    private static final class State {
        Path migrated;
        Workflow workflow;
        WorkflowApplication app;
        WorkflowDefinition definition;
    }

    private static DynamicTest stage(String file, String stage, Checks.Check body) {
        String reason = KnownSdk8Issues.reason(stage, file);
        return dynamicTest(reason == null ? stage : stage + "  [KNOWN ISSUE]",
                () -> Checks.run(stage, file, reason, body));
    }

    /** Skips (does not fail) a stage whose predecessor did not complete; that stage reports itself. */
    private static <T> T requireNonNull(T value, String previousStage) {
        assumeTrue(value != null, "skipped: previous stage '" + previousStage + "' did not complete");
        return value;
    }

    private static void run(WorkflowDefinition definition, WorkflowApplication app, Path migrated)
            throws Exception {
        assumeTrue(!callsServices(migrated),
                "not executed: the workflow calls external services (verified up to 'builds')");
        registerStubSubWorkflows(app, migrated);
        WorkflowInstance instance = definition.instance(Map.of());
        var future = instance.start();
        try {
            future.get(3, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException waiting) {
            // still running: acceptable only if it is parked on an event
            assertEquals(WorkflowStatus.WAITING, instance.status(),
                    "a workflow that does not finish must be waiting for an event");
            instance.cancel();
            return;
        }
        assertEquals(WorkflowStatus.COMPLETED, instance.status());
        assertNotNull(instance.output());
    }

    /**
     * The 0.8 examples reference child workflows that are not part of the example, but SDK 8 needs
     * the target of a {@code run: workflow} task to be registered. A minimal stub is registered for
     * each one, so the parent's run task is genuinely resolved and executed; the child's own
     * behaviour is not under test.
     */
    private static void registerStubSubWorkflows(WorkflowApplication app, Path migrated) throws Exception {
        Set<List<String>> targets = new LinkedHashSet<>();
        collectRunWorkflows(new YAMLMapper().readTree(Files.readString(migrated)), targets);
        for (List<String> t : targets) {
            String stub = """
                    document:
                      dsl: 1.0.0
                      namespace: %s
                      name: %s
                      version: %s
                    do:
                    - stub:
                        set:
                          stub: true
                    """.formatted(t.get(0), t.get(1), t.get(2));
            Path stubFile = Files.writeString(Files.createTempFile(out, "stub-", ".yaml"), stub);
            app.workflowDefinition(
                    WorkflowReader.readWorkflow(stubFile, WorkflowFormat.YAML, WorkflowReader.validation()));
        }
    }

    private static void collectRunWorkflows(JsonNode node, Set<List<String>> out) {
        JsonNode wf = node.path("run").path("workflow");
        if (wf.isObject()) {
            out.add(List.of(wf.path("namespace").asText(), wf.path("name").asText(), wf.path("version").asText()));
        }
        node.forEach(child -> collectRunWorkflows(child, out));
    }

    /** True if the migrated document contains any {@code call} task, i.e. would contact a service. */
    private static boolean callsServices(Path migrated) throws Exception {
        return Files.readString(migrated).contains("call: ");
    }

    /** Guard so a silently empty fixture directory cannot make the suite pass vacuously. */
    @org.junit.jupiter.api.Test
    void fixturesArePresent() {
        assertTrue(MigratedWorkflows.inputs().size() >= 30, "expected the 0.8 README examples");
    }
}
