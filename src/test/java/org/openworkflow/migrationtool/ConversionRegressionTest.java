package org.openworkflow.migrationtool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openworkflow.migrationtool.report.ReportCollector;

/** Targeted tests for fixes surfaced by the spec example suite. */
class ConversionRegressionTest {

    @BeforeEach
    void initCollector() {
        ReportCollector.init("test");
    }

    @ParameterizedTest(name = "version \"{0}\" -> \"{1}\"")
    @CsvSource({
        "1.0,        1.0.0",
        "1,          1.0.0",
        "2.3,        2.3.0",
        "1.2.3,      1.2.3",
        "1.2.3-rc.1, 1.2.3-rc.1",
        "1.2.3+b5,   1.2.3+b5",
        "v1,         0.0.1",
        "latest,     0.0.1",
        "1.0.0.0,    0.0.1",
    })
    void versionIsNormalisedToSemver(String in, String expected) {
        assertEquals(expected, SpecConvert.normaliseVersion(in));
    }

    @Test
    void missingVersionDefaultsAndStaysQuiet() {
        assertEquals("0.0.1", SpecConvert.normaliseVersion(null));
        assertTrue(ReportCollector.get().getReport().issues.isEmpty());
    }

    @Test
    void nonSemverVersionIsReported() {
        SpecConvert.normaliseVersion("latest");
        assertEquals(1, ReportCollector.get().getReport().summary.statistics.warningsCount);
    }

    @Test
    void paddedVersionIsInformationalOnly() {
        SpecConvert.normaliseVersion("1.0");
        assertEquals(0, ReportCollector.get().getReport().summary.statistics.warningsCount);
        assertEquals(1, ReportCollector.get().getReport().issues.size());
    }

    @Test
    void endOnDataConditionAndDefaultBecomesEndNotTodo(@TempDir Path dir) throws IOException {
        Path in = dir.resolve("end-switch.yaml");
        Files.writeString(in, """
                id: endswitch
                version: '1.0'
                specVersion: '0.8'
                name: End switch
                start: Check
                states:
                - name: Check
                  type: switch
                  dataConditions:
                  - name: Done
                    condition: "${ .done }"
                    end: true
                  - name: More
                    condition: "${ .more }"
                    transition: Check
                  defaultCondition:
                    end: true
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertFalse(r.yaml().contains("TODO"), r.yaml());
        JsonNode cases = r.tree().path("do").get(0).path("Check").path("switch");
        assertEquals("end", cases.get(0).path("done").path("then").asText());
        assertEquals("Check", cases.get(1).path("more").path("then").asText());
        assertEquals("end", cases.get(2).path("default").path("then").asText());
        assertEquals(0, r.validationErrors());
        assertEquals("1.0.0", r.tree().path("document").path("version").asText());
    }

    // ---- 0.8 `functions` -> 1.0 `use.functions` ------------------------------------------------

    private static Path writeWorkflow(Path dir, String functionsBlock) throws IOException {
        Path in = dir.resolve("fn.yaml");
        Files.writeString(in, """
                id: fn
                version: '1.0'
                specVersion: '0.8'
                name: Fn
                start: Run
                %s
                states:
                - name: Run
                  type: operation
                  actions:
                  - functionRef: { refName: Get status, arguments: { id: "${ .id }" } }
                  end: true
                """.formatted(functionsBlock));
        return in;
    }

    @Test
    void restFunctionBecomesOpenApiCallInUseFunctions(@TempDir Path dir) throws IOException {
        Path in = writeWorkflow(dir, """
                functions:
                - name: Get status
                  operation: http://api.example.org/books.json#getStatus
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        JsonNode fn = r.tree().path("use").path("functions").path("Get status");
        assertEquals("openapi", fn.path("call").asText());
        assertEquals("getStatus", fn.path("with").path("operationId").asText());
        assertEquals("http://api.example.org/books.json",
                fn.path("with").path("document").path("endpoint").asText());
        // the action's call keeps the name, which now resolves against use.functions
        assertEquals("Get status",
                r.tree().path("do").get(0).path("Run").path("do").get(0).path("Get status").path("call").asText());
        assertEquals(0, r.reportErrors());
    }

    @Test
    void functionTypesWithNoStaticEquivalentAreReportedNotEmitted(@TempDir Path dir) throws IOException {
        Path in = writeWorkflow(dir, """
                functions:
                - name: Get status
                  type: expression
                  operation: ".a + 1"
                - name: Other
                  type: asyncapi
                  operation: banking.yaml#send
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertTrue(r.tree().path("use").isMissingNode(), "nothing migratable, so no `use` block");
        assertEquals(2, r.report().issues.stream()
                .filter(i -> "functions[Get status]".equals(i.sourceLocation)
                        || "functions[Other]".equals(i.sourceLocation))
                .count());
    }

    @Test
    void malformedFunctionOperationIsReported(@TempDir Path dir) throws IOException {
        Path in = writeWorkflow(dir, """
                functions:
                - name: Get status
                  operation: no-fragment-here
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertTrue(r.tree().path("use").isMissingNode());
        assertEquals(1, r.report().summary.statistics.warningsCount);
    }

    @Test
    void externalFunctionsReferenceIsReported(@TempDir Path dir) throws IOException {
        Path in = writeWorkflow(dir, "functions: file://functions.json");

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertTrue(r.tree().path("use").isMissingNode());
        assertEquals(1, r.report().summary.statistics.warningsCount);
    }

    @Test
    void externalFunctionsFileBesideTheWorkflowIsLoaded(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("fns.json"), """
                { "functions": [ { "name": "Get status", "operation": "http://api.example.org/b.json#getStatus" } ] }
                """);
        Path in = writeWorkflow(dir, "functions: file://fns.json");

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertEquals("getStatus",
                r.tree().path("use").path("functions").path("Get status").path("with").path("operationId").asText());
        assertEquals(0, r.report().summary.statistics.warningsCount);
    }

    @Test
    void externalEventsFileBesideTheWorkflowResolvesEventTypes(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("evs.yml"), """
                events:
                - name: ReqEvent
                  type: org.example.request
                  source: /a
                """);
        Path in = dir.resolve("ev.yaml");
        Files.writeString(in, """
                id: ev
                version: '1.0'
                specVersion: '0.8'
                name: Ev
                start: Run
                events: evs.yml
                states:
                - name: Run
                  type: operation
                  actions:
                  - eventRef: { triggerEventRef: ReqEvent, invoke: async }
                  end: true
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertEquals("org.example.request",
                actionTasks(r).get(0).path("ReqEvent").path("emit").path("event").path("with").path("type").asText());
    }

    @Test
    void noFunctionsMeansNoUseBlock(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeWorkflow(dir, ""), "default");

        assertTrue(r.tree().path("use").isMissingNode());
    }

    // ---- action subFlowRef / eventRef -> run: workflow / emit(+listen) ---------------------------

    private static Path writeActions(Path dir, String actions) throws IOException {
        Path in = dir.resolve("actions.yaml");
        Files.writeString(in, """
                id: actions
                version: '1.0'
                specVersion: '0.8'
                name: Actions
                start: Run
                events:
                - name: ReqEvent
                  type: org.example.request
                  source: /a
                - name: ResEvent
                  type: org.example.response
                  source: /b
                states:
                - name: Run
                  type: operation
                  actions:
                %s
                  end: true
                """.formatted(actions.indent(2).stripTrailing()));
        return in;
    }

    private static JsonNode actionTasks(ExampleMigrator.Result r) {
        return r.tree().path("do").get(0).path("Run").path("do");
    }

    @Test
    void subFlowRefObjectBecomesRunWorkflow(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeActions(dir, """
                - subFlowRef: { workflowId: child, version: '2.0', invoke: sync }
                """), "myns");

        JsonNode wf = actionTasks(r).get(0).path("child").path("run").path("workflow");
        assertEquals("myns", wf.path("namespace").asText());
        assertEquals("child", wf.path("name").asText());
        assertEquals("2.0.0", wf.path("version").asText());
        assertTrue(actionTasks(r).get(0).path("child").path("run").path("await").asBoolean());
        assertFalse(r.yaml().contains("_warning"), r.yaml());
        assertEquals(0, r.validationErrors());
        assertEquals(0, r.reportErrors());
    }

    @Test
    void bareStringSubFlowRefDefaultsToSyncAndDefaultVersion(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeActions(dir, """
                - subFlowRef: child
                """), "default");

        JsonNode run = actionTasks(r).get(0).path("child").path("run");
        assertEquals("0.0.1", run.path("workflow").path("version").asText());
        assertTrue(run.path("await").asBoolean());
        assertEquals(0, r.validationErrors());
    }

    @Test
    void asyncSubFlowRefDoesNotAwaitAndReportsOnParentComplete(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeActions(dir, """
                - subFlowRef: { workflowId: child, version: '1.0.0', invoke: async, onParentComplete: continue }
                """), "default");

        assertFalse(actionTasks(r).get(0).path("child").path("run").path("await").asBoolean());
        assertTrue(r.report().issues.stream().anyMatch(i -> i.message.contains("onParentComplete")));
    }

    @Test
    void eventRefWithResultBecomesEmitThenListenWithTimeout(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeActions(dir, """
                - name: Ask
                  eventRef:
                    triggerEventRef: ReqEvent
                    resultEventRef: ResEvent
                    resultEventTimeout: PT30S
                    data: { id: 1 }
                """), "default");

        JsonNode ask = actionTasks(r).get(0).path("Ask").path("do");
        JsonNode emit = ask.get(0).path("AskEmit").path("emit").path("event").path("with");
        assertEquals("org.example.request", emit.path("type").asText());
        assertEquals(1, emit.path("data").path("id").asInt());
        JsonNode listen = ask.get(1).path("AskResult");
        assertEquals("org.example.response",
                listen.path("listen").path("to").path("any").get(0).path("with").path("type").asText());
        assertEquals(30, listen.path("timeout").path("after").path("seconds").asInt());
        assertFalse(r.yaml().contains("_warning"), r.yaml());
        assertEquals(0, r.validationErrors());
        assertEquals(0, r.reportErrors());
    }

    @Test
    void asyncEventRefIsAJustAnEmit(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeActions(dir, """
                - eventRef: { triggerEventRef: ReqEvent, resultEventRef: ResEvent, invoke: async }
                """), "default");

        JsonNode task = actionTasks(r).get(0).path("ReqEvent");
        assertEquals("org.example.request", task.path("emit").path("event").path("with").path("type").asText());
        assertEquals(1, actionTasks(r).size());
    }

    // ---- data filters are reported, never silently dropped ---------------------------------------

    @Test
    void actionDataFilterIsMigratedAndReportedAsInfo(@TempDir Path dir) throws IOException {
        Path in = dir.resolve("f.yaml");
        Files.writeString(in, """
                id: f
                version: '1.0'
                specVersion: '0.8'
                name: F
                start: Run
                functions:
                - name: Get
                  operation: http://api.example.org/a.json#get
                states:
                - name: Run
                  type: operation
                  actions:
                  - functionRef: { refName: Get }
                    actionDataFilter: { results: "${ .greeting }", toStateData: "${ .out }" }
                  end: true
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        var issue = r.report().issues.stream()
                .filter(i -> i.sourceLocation.endsWith("actionDataFilter")).findFirst().orElseThrow();
        assertTrue(issue.original.contains("${ .greeting }"), issue.original);
        assertTrue(issue.original.contains("toStateData"), issue.original);
        assertEquals("INFO", issue.severity);
        assertEquals(0, r.report().summary.statistics.warningsCount);
        assertTrue(r.yaml().contains("output:"), "the call task must carry an output.as");
    }

    @Test
    void fromStateDataIsStillReportedAsAWarning(@TempDir Path dir) throws IOException {
        Path in = dir.resolve("fsd.yaml");
        Files.writeString(in, """
                id: fsd
                version: '1.0'
                specVersion: '0.8'
                name: Fsd
                start: Run
                functions:
                - name: Get
                  operation: http://api.example.org/a.json#get
                states:
                - name: Run
                  type: operation
                  actions:
                  - functionRef: { refName: Get }
                    actionDataFilter: { fromStateData: "${ .a }" }
                  end: true
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertTrue(r.report().issues.stream().anyMatch(
                i -> i.sourceLocation.endsWith("actionDataFilter") && "WARNING".equals(i.severity)));
    }

    @Test
    void actionsOutsideSequentialOperationStatesWarnThatResultsAreNotMerged(@TempDir Path dir) throws IOException {
        Path in = dir.resolve("p.yaml");
        Files.writeString(in, """
                id: p
                version: '1.0'
                specVersion: '0.8'
                name: P
                start: Run
                functions:
                - name: Get
                  operation: http://api.example.org/a.json#get
                states:
                - name: Run
                  type: operation
                  actionMode: parallel
                  actions:
                  - functionRef: { refName: Get }
                  end: true
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertTrue(r.report().issues.stream().anyMatch(
                i -> i.message.contains("replaces the data") && "WARNING".equals(i.severity)),
                "an un-merged call result must not pass silently");
        assertFalse(r.yaml().contains("output:"));
    }

    @Test
    void stateDataFilterIsReported(@TempDir Path dir) throws IOException {
        Path in = dir.resolve("s.yaml");
        Files.writeString(in, """
                id: s
                version: '1.0'
                specVersion: '0.8'
                name: S
                start: Wait
                states:
                - name: Wait
                  type: sleep
                  duration: PT1S
                  stateDataFilter: { input: "${ .a }", output: "${ .b }" }
                  end: true
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertTrue(r.report().issues.stream().anyMatch(
                i -> "states[Wait].stateDataFilter".equals(i.sourceLocation) && i.original.contains("${ .b }")));
        assertEquals(1, r.report().summary.statistics.warningsCount);
    }

    @Test
    void emptyDataFilterIsNotReported(@TempDir Path dir) throws IOException {
        Path in = dir.resolve("e.yaml");
        Files.writeString(in, """
                id: e
                version: '1.0'
                specVersion: '0.8'
                name: E
                start: Wait
                states:
                - name: Wait
                  type: sleep
                  duration: PT1S
                  stateDataFilter: {}
                  end: true
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertEquals(0, r.report().summary.statistics.warningsCount);
    }

    // ---- forEach loop variable and action condition ----------------------------------------------

    private static Path writeForEach(Path dir, String iterationParam, String actions) throws IOException {
        Path in = dir.resolve("fe.yaml");
        Files.writeString(in, """
                id: fe
                version: '1.0'
                specVersion: '0.8'
                name: Fe
                start: Loop
                functions:
                - name: Get
                  operation: http://api.example.org/a.json#get
                states:
                - name: Loop
                  type: foreach
                  inputCollection: "${ .items }"
                  iterationParam: %s
                  actions:
                %s
                  end: true
                """.formatted(iterationParam, actions.indent(2).stripTrailing()));
        return in;
    }

    @Test
    void forEachLoopVariableReadsBecomeVariableReferences(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeForEach(dir, "item", """
                - functionRef: { refName: Get, arguments: { id: "${ .item.id }", other: "${ .order.item }" } }
                """), "default");

        JsonNode loop = r.tree().path("do").get(0).path("Loop");
        assertEquals("item", loop.path("for").path("each").asText());
        JsonNode with = loop.path("do").get(0).path("Get").path("with");
        assertEquals("${ $item.id }", with.path("id").asText());
        assertEquals("${ .order.item }", with.path("other").asText(), "a field named item on another object must not change");
        assertTrue(r.report().issues.stream().anyMatch(i -> i.message.contains("loop variable")));
    }

    @Test
    void forEachIterationParamWrittenAsExpressionBecomesAName(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeForEach(dir, "\"${ .tx }\"", """
                - functionRef: { refName: Get, arguments: { v: "${ .tx }" } }
                """), "default");

        JsonNode loop = r.tree().path("do").get(0).path("Loop");
        assertEquals("tx", loop.path("for").path("each").asText());
        assertEquals("${ $tx }", loop.path("do").get(0).path("Get").path("with").path("v").asText());
    }

    @Test
    void unusableIterationParamFallsBackToItemAndWarns(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeForEach(dir, "\"${ .a.b }\"", """
                - functionRef: { refName: Get }
                """), "default");

        assertEquals("item", r.tree().path("do").get(0).path("Loop").path("for").path("each").asText());
        assertTrue(r.report().issues.stream().anyMatch(
                i -> i.sourceLocation.endsWith("iterationParam") && "WARNING".equals(i.severity)));
    }

    @Test
    void actionConditionBecomesIf(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeForEach(dir, "tx", """
                - functionRef: { refName: Get }
                  condition: "${ .tx > 5 }"
                """), "default");

        assertEquals("${ $tx > 5 }", r.tree().path("do").get(0).path("Loop").path("do").get(0).path("Get").path("if").asText());
    }

    @Test
    void conditionUsingConstIsWarned(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeForEach(dir, "tx", """
                - functionRef: { refName: Get }
                  condition: "${ .tx > $CONST.limit }"
                """), "default");

        assertTrue(r.report().issues.stream().anyMatch(
                i -> i.sourceLocation.endsWith(".condition") && i.message.contains("$CONST")
                        && "WARNING".equals(i.severity)));
    }

    @Test
    void forEachEventRefDataGetsTheLoopVariableToo(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeForEach(dir, "item", """
                - eventRef: { triggerEventRef: ReqEvent, data: { id: "${ .item.id }" }, invoke: async }
                """).toAbsolutePath(), "default");
        // the source has no events block, so the trigger name is used as the type
        JsonNode emit = r.tree().path("do").get(0).path("Loop").path("do").get(0).path("ReqEvent")
                .path("emit").path("event").path("with");
        assertEquals("${ $item.id }", emit.path("data").path("id").asText(), r.yaml());
    }

    @Test
    void forEachBatchSizeIsReportedAsDropped(@TempDir Path dir) throws IOException {
        Path in = writeForEach(dir, "item", """
                - functionRef: { refName: Get }
                """);
        Files.writeString(in, Files.readString(in).replace("iterationParam: item", "iterationParam: item\n  batchSize: 3"));

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertTrue(r.report().issues.stream().anyMatch(
                i -> i.sourceLocation.endsWith("batchSize") && "WARNING".equals(i.severity)));
    }

    // ---- event and callback states ---------------------------------------------------------------

    private static Path writeEventWorkflow(Path dir, String waitingState) throws IOException {
        Path in = dir.resolve("ev.yaml");
        Files.writeString(in, """
                id: ev
                version: '1.0'
                specVersion: '0.8'
                name: Ev
                start: Wait
                events:
                - name: EvA
                  type: t.a
                  source: s
                - name: EvB
                  type: t.b
                  source: s
                functions:
                - name: Fa
                  operation: http://api.example.org/a.json#a
                states:
                """ + waitingState.indent(0));
        return in;
    }

    private static final String TWO_ENTRY_EVENT_STATE = """
            - name: Wait
              type: event
              onEvents:
              - eventRefs: [EvA]
                eventDataFilter: { data: "${ .v }", toStateData: "${ .fromA }" }
                actions:
                - functionRef: Fa
              - eventRefs: [EvB]
                actions:
                - functionRef: Fa
              end: true
            """;

    @Test
    void eventStateWaitsInADoThatKeepsTheStateDataAndEvents(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeEventWorkflow(dir, TWO_ENTRY_EVENT_STATE), "default");

        JsonNode steps = r.tree().path("do").get(0).path("Wait").path("do");
        JsonNode listen = steps.get(0).path("WaitListen");
        assertEquals("envelope", listen.path("listen").path("read").asText());
        assertEquals("${ {events: ., state: $input} }", listen.path("output").path("as").asText());
        assertEquals("${ $output.events }", listen.path("export").path("as").asText());
        assertEquals("${ .state }", steps.get(1).path("WaitRestore").path("set").asText());
        assertEquals(0, r.validationErrors(), r.yaml());
        assertEquals(0, r.reportErrors());
    }

    @Test
    void eventGroupsAreGuardedByTheReceivedEventTypeNotByTheLoopItem(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeEventWorkflow(dir, TWO_ENTRY_EVENT_STATE), "default");

        JsonNode steps = r.tree().path("do").get(0).path("Wait").path("do");
        assertEquals("${ any($context[]; .type == \"t.a\") }", steps.get(2).path("eva").path("if").asText());
        assertEquals("${ any($context[]; .type == \"t.b\") }", steps.get(3).path("evb").path("if").asText());
        // verified on SDK 8: `.item` is null inside a listen foreach, so a guard on it never matched
        assertFalse(r.yaml().contains(".item"), r.yaml());
        assertFalse(r.yaml().contains("foreach"), r.yaml());
    }

    @Test
    void eventDataFilterBecomesAMergeStepAndIsReportedAsMigrated(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeEventWorkflow(dir, TWO_ENTRY_EVENT_STATE), "default");

        JsonNode group = r.tree().path("do").get(0).path("Wait").path("do").get(2).path("eva").path("do");
        String merge = group.get(0).path("mergeEvents").path("set").asText();
        assertTrue(merge.contains("$context[]") && merge.contains("(.fromA)"), merge);
        assertTrue(r.report().issues.stream().anyMatch(i -> i.sourceLocation.endsWith(".eventDataFilter")
                && "INFO".equals(i.severity) && i.original.contains("toStateData")));
        assertTrue(r.report().issues.stream().noneMatch(i -> i.sourceLocation.endsWith(".eventDataFilter")
                && "WARNING".equals(i.severity)));
    }

    @Test
    void useDataFalseSkipsTheMergeStep(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeEventWorkflow(dir, """
                - name: Wait
                  type: event
                  onEvents:
                  - eventRefs: [EvA]
                    eventDataFilter: { useData: false }
                    actions:
                    - functionRef: Fa
                  end: true
                """), "default");

        JsonNode group = r.tree().path("do").get(0).path("Wait").path("do").get(2).path("eva").path("do");
        assertEquals(1, group.size(), r.yaml());
        assertEquals("Fa", group.get(0).fieldNames().next());
    }

    @Test
    void exclusiveFalseGroupsAreNotGuarded(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeEventWorkflow(dir, """
                - name: Wait
                  type: event
                  exclusive: false
                  onEvents:
                  - eventRefs: [EvA, EvB]
                    actions:
                    - functionRef: Fa
                  end: true
                """), "default");

        JsonNode group = r.tree().path("do").get(0).path("Wait").path("do").get(2).path("eva");
        assertTrue(group.path("if").isMissingNode(), r.yaml());
        assertEquals(2, r.tree().path("do").get(0).path("Wait").path("do").get(0).path("WaitListen")
                .path("listen").path("to").path("all").size());
    }

    @Test
    void callbackRouteNoLongerReadsATypeFieldThatTheStateDataDoesNotHave(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeEventWorkflow(dir, """
                - name: Wait
                  type: callback
                  action: { functionRef: Fa }
                  eventRef: EvA
                  eventDataFilter: { data: "${ .v }", toStateData: "${ .answer }" }
                  end: true
                """), "default");

        JsonNode steps = r.tree().path("do").get(0).path("Wait").path("do");
        // verified on SDK 8: after a listen the data is an array, so `.type == ...` raised an expression error
        assertFalse(r.yaml().contains(".type =="), r.yaml());
        assertEquals("${ true }", steps.get(2).path("WaitRoute").path("switch").get(0)
                .path("callbackReceived").path("when").asText());
        String merge = steps.get(1).path("WaitListen").path("output").path("as").asText();
        assertTrue(merge.contains("reduce $events[] as $e ($input;") && merge.contains("(.answer)"), merge);
        assertEquals(0, r.validationErrors(), r.yaml());
    }

    @Test
    void callbackActionResultIsMergedIntoTheStateData(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeEventWorkflow(dir, """
                - name: Wait
                  type: callback
                  action: { functionRef: Fa }
                  eventRef: EvA
                  end: true
                """), "default");

        String as = r.tree().path("do").get(0).path("Wait").path("do").get(0).path("Fa").path("output").path("as").asText();
        assertTrue(as.contains("m($input;"), as);
    }

    @Test
    void stateDataFilterIsMigratedOnEventAndCallbackStates(@TempDir Path dir) throws IOException {
        ExampleMigrator.Result r = ExampleMigrator.migrate(writeEventWorkflow(dir, """
                - name: Wait
                  type: event
                  onEvents:
                  - eventRefs: [EvA]
                  stateDataFilter: { output: "${ .x }" }
                  end: true
                """), "default");

        assertEquals("${ .x }", r.tree().path("do").get(0).path("Wait").path("output").path("as").asText());
        assertTrue(r.report().issues.stream().anyMatch(i -> "states[Wait].stateDataFilter".equals(i.sourceLocation)
                && "INFO".equals(i.severity)));
    }
}
