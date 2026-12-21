package org.openworkflow.migrationtool.transformer;

import com.fasterxml.jackson.databind.JsonNode;
import org.openworkflow.migrationtool.report.MigrationReport.Category;
import org.openworkflow.migrationtool.report.MigrationReport.Severity;
import org.openworkflow.migrationtool.report.ReportCollector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import org.openworkflow.migrationtool.SpecConvert;

// 0.8
import io.serverlessworkflow.api.actions.Action;
import io.serverlessworkflow.api.events.EventDefinition;
import io.serverlessworkflow.api.states.DefaultState;
import io.serverlessworkflow.api.transitions.Transition;

// 1.0
import io.serverlessworkflow.api.types.AnyEventConsumptionStrategy;
import io.serverlessworkflow.api.types.DoTask;
import io.serverlessworkflow.api.types.EmitEventDefinition;
import io.serverlessworkflow.api.types.EmitTask;
import io.serverlessworkflow.api.types.EmitTaskConfiguration;
import io.serverlessworkflow.api.types.EventData;
import io.serverlessworkflow.api.types.EventFilter;
import io.serverlessworkflow.api.types.EventProperties;
import io.serverlessworkflow.api.types.ListenTask;
import io.serverlessworkflow.api.types.ListenTaskConfiguration;
import io.serverlessworkflow.api.types.ListenTo;
import io.serverlessworkflow.api.types.RunTask;
import io.serverlessworkflow.api.types.RunTaskConfigurationUnion;
import io.serverlessworkflow.api.types.RunWorkflow;
import io.serverlessworkflow.api.types.SubflowConfiguration;
import io.serverlessworkflow.api.types.TaskTimeout;
import io.serverlessworkflow.api.types.Timeout;
import io.serverlessworkflow.api.types.TimeoutAfter;
import io.serverlessworkflow.api.types.CallFunction;
import io.serverlessworkflow.api.types.CallTask;
import io.serverlessworkflow.api.types.FlowDirective;
import io.serverlessworkflow.api.types.FlowDirectiveEnum;
import io.serverlessworkflow.api.types.FunctionArguments;
import io.serverlessworkflow.api.types.Set;
import io.serverlessworkflow.api.types.SetTask;
import io.serverlessworkflow.api.types.SetTaskConfiguration;
import io.serverlessworkflow.api.types.Task;
import io.serverlessworkflow.api.types.TaskItem;
import java.util.Map;

public class util {

    private static final Logger log = LoggerFactory.getLogger(util.class);
    /**
     * Convert a single 0.8 action to a 1.0 TaskItem.
     *
     * A functionRef action becomes a CallFunction task keyed by the function's refName.
     * Arguments (JsonNode object) are copied as additional properties on FunctionArguments.
     */
    protected static TaskItem convertAction(Action action, String namespace,
            Map<String, String> eventTypeByName) {
        return convertAction(action, namespace, eventTypeByName, false);
    }

    /**
     * @param mergeResult when true a {@code call} task's result is merged into the state data, as 0.8
     *                    does (see {@link DataFlow}); only done where that is implemented and tested
     *                    (sequential operation states). Elsewhere the result replaces the data, which
     *                    is reported.
     */
    protected static TaskItem convertAction(Action action, String namespace,
            Map<String, String> eventTypeByName, boolean mergeResult) {
        TaskItem item = convertActionBody(action, namespace, eventTypeByName, mergeResult);
        applyCondition(action, item);
        return item;
    }

    /** 0.8 action {@code condition} → 1.0 {@code if} on the converted task. */
    private static void applyCondition(Action action, TaskItem item) {
        String condition = action.getCondition();
        if (condition == null || condition.isBlank()) {
            return;
        }
        Object task = item.getTask().get();
        if (task instanceof io.serverlessworkflow.api.types.CallTask call) {
            task = call.get();
        }
        if (task instanceof io.serverlessworkflow.api.types.TaskBase base) {
            base.setIf(DataFlow.wrap(condition));
        }
        String location = "action(" + actionLabel(action) + ").condition";
        if (condition.contains("$CONST")) {
            ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature, location,
                    "The condition refers to $CONST; 0.8 constants are not migrated, so it will not evaluate.",
                    condition, null, "Replace $CONST references with a value or a 1.0 expression.");
        } else {
            ReportCollector.get().addIssue(Severity.INFO, Category.state_transformation, location,
                    "Action condition migrated to the task's `if`.", condition, DataFlow.wrap(condition), null);
        }
    }

    private static TaskItem convertActionBody(Action action, String namespace,
            Map<String, String> eventTypeByName, boolean mergeResult) {
        boolean isCall = action.getFunctionRef() != null && action.getSubFlowRef() == null
                && action.getEventRef() == null;
        boolean merged = mergeResult && isCall;
        DataFilters.reportAction(actionLabel(action), action.getActionDataFilter(), merged);
        if (isCall && !merged && action.getActionDataFilter() == null) {
            ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature,
                    "action(" + actionLabel(action) + ")",
                    "In 0.8 this action's result is merged into the state data; here it replaces the data, "
                            + "so later tasks will not see data produced earlier.",
                    null, null, "Merge the result into `$input` with `output.as` if later tasks need earlier data.");
        }
        if (action.getSubFlowRef() != null) {
            return convertSubFlow(action, namespace);
        }
        if (action.getEventRef() != null) {
            return convertEventRef(action, eventTypeByName);
        }
        if (action.getFunctionRef() != null) {
            String refName = action.getFunctionRef().getRefName() != null
                    ? action.getFunctionRef().getRefName() : "function";

            FunctionArguments args = new FunctionArguments();
            JsonNode arguments = action.getFunctionRef().getArguments();
            if (arguments != null && arguments.isObject()) {
                arguments.fields().forEachRemaining(e -> args.setAdditionalProperty(e.getKey(), e.getValue()));
            }

            CallFunction callFn = new CallFunction()
                    .withCall(refName)
                    .withWith(args);

            String taskName = action.getName() != null ? action.getName() : refName;
            TaskItem callItem = new TaskItem(taskName,
                    new Task().withCallTask(new CallTask().withCallFunction(callFn)));
            if (merged) {
                DataFlow.applyMerge(callItem, action.getActionDataFilter());
            }
            return callItem;
        }

        // Fallback: unsupported action type — emit a set task with a warning marker
        String actionName = action.getName() != null ? action.getName() : "unknown";
        log.warn("Action has no functionRef, eventRef or subFlowRef; emitting placeholder set task.");
        ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature,
                "action(" + actionName + ")",
                "Action has no functionRef, eventRef or subFlowRef; a placeholder set task was emitted.",
                null, null, "Replace the placeholder set task with the correct 1.0 task.");
        SetTaskConfiguration cfg = new SetTaskConfiguration();
        cfg.setAdditionalProperty("_warning", "unsupported action type");
        SetTask setTask = new SetTask().withSet(new Set().withSetTaskConfiguration(cfg));
        String taskName = action.getName() != null ? action.getName() : "unsupportedAction";
        return new TaskItem(taskName, new Task().withSetTask(setTask));
    }

    private static String actionLabel(Action action) {
        if (action.getName() != null) {
            return action.getName();
        }
        if (action.getFunctionRef() != null && action.getFunctionRef().getRefName() != null) {
            return action.getFunctionRef().getRefName();
        }
        return "unknown";
    }

    /**
     * 0.8 subFlowRef → 1.0 {@code run: workflow}.
     *
     * name ← workflowId, namespace ← the migration namespace, version ← the 0.8 version
     * (normalised to semver; "0.0.1" when absent, which is what the migrated workflow itself gets
     * and the SDK default, since the 1.0 runtime matches the sub-workflow id exactly), await ← invoke is sync (the 0.8 default).
     * onParentComplete has no 1.0 equivalent and is reported when it can matter (async calls).
     */
    private static TaskItem convertSubFlow(Action action, String namespace) {
        io.serverlessworkflow.api.functions.SubFlowRef ref = action.getSubFlowRef();
        String workflowId = ref.getWorkflowId() != null ? ref.getWorkflowId() : "subflow";
        String taskName = action.getName() != null ? action.getName() : workflowId;
        String location = "action(" + taskName + ").subFlowRef";

        String version = SpecConvert.normaliseVersion(null);
        if (ref.getVersion() != null && !ref.getVersion().isBlank()) {
            version = SpecConvert.normaliseVersion(ref.getVersion());
        } else {
            ReportCollector.get().addIssue(Severity.INFO, Category.state_transformation, location,
                    "subFlowRef has no version; run.workflow.version was set to the default '0.0.1'.",
                    null, version,
                    "The sub-workflow must be registered with the target runtime under this namespace and name.");
        }

        boolean async = ref.getInvoke() == io.serverlessworkflow.api.functions.SubFlowRef.Invoke.ASYNC;
        if (async) {
            ReportCollector.get().addIssue(Severity.INFO, Category.unsupported_feature, location,
                    "onParentComplete ("
                            + (ref.getOnParentComplete() != null ? ref.getOnParentComplete().value() : "terminate")
                            + ") has no 1.0 equivalent; the async sub-workflow run was emitted with await: false.",
                    null, null, "Verify the parent-completion behaviour of the sub-workflow.");
        }

        RunWorkflow runWorkflow = new RunWorkflow().withWorkflow(new SubflowConfiguration()
                .withNamespace(namespace)
                .withName(workflowId)
                .withVersion(version));
        runWorkflow.withAwait(!async);
        RunTask runTask = new RunTask().withRun(new RunTaskConfigurationUnion().withRunWorkflow(runWorkflow));
        return new TaskItem(taskName, new Task().withRunTask(runTask));
    }

    /**
     * 0.8 action eventRef → 1.0 {@code emit} of the trigger event. When the action waits for a
     * result event (invoke sync, the default, and a resultEventRef is given) the emit is followed
     * by a {@code listen} for that event, with resultEventTimeout as the listen timeout; the pair
     * is wrapped in a do task named after the action.
     */
    private static TaskItem convertEventRef(Action action, Map<String, String> eventTypeByName) {
        io.serverlessworkflow.api.events.EventRef ref = action.getEventRef();
        String triggerRef = ref.getTriggerEventRef() != null ? ref.getTriggerEventRef() : "event";
        String taskName = action.getName() != null ? action.getName() : triggerRef;
        String location = "action(" + taskName + ").eventRef";

        EventProperties props = new EventProperties()
                .withType(eventTypeByName.getOrDefault(triggerRef, triggerRef));
        JsonNode data = ref.getData();
        if (data != null && !data.isNull()) {
            props.withData(data.isTextual()
                    ? new EventData().withRuntimeExpression(data.asText())
                    : new EventData().withObject(data));
        }
        if (ref.getContextAttributes() != null) {
            ref.getContextAttributes().forEach(props::withAdditionalProperty);
        }
        EmitTask emitTask = new EmitTask().withEmit(new EmitTaskConfiguration()
                .withEvent(new EmitEventDefinition().withWith(props)));
        TaskItem emitItem = new TaskItem(taskName, new Task().withEmitTask(emitTask));

        boolean async = ref.getInvoke() == io.serverlessworkflow.api.events.EventRef.Invoke.ASYNC;
        String resultRef = ref.getResultEventRef();
        if (async || resultRef == null) {
            return emitItem;
        }

        ListenTask listenTask = new ListenTask().withListen(new ListenTaskConfiguration().withTo(
                new ListenTo().withAnyEventConsumptionStrategy(new AnyEventConsumptionStrategy()
                        .withAny(Collections.singletonList(new EventFilter().withWith(
                                new EventProperties().withType(eventTypeByName.getOrDefault(resultRef, resultRef))))))));
        if (ref.getResultEventTimeout() != null) {
            try {
                listenTask.withTimeout(new TaskTimeout().withTaskTimeoutDefinition(new Timeout()
                        .withAfter(new TimeoutAfter().withDurationInline(
                                Sleep.parseDuration(ref.getResultEventTimeout())))));
            } catch (IllegalArgumentException e) {
                ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature, location,
                        "resultEventTimeout '" + ref.getResultEventTimeout() + "' is not a valid ISO 8601 duration; no timeout was set.",
                        ref.getResultEventTimeout(), null, "Add a timeout to the listen task if one is required.");
            }
        }
        List<TaskItem> steps = new ArrayList<>();
        steps.add(new TaskItem(taskName + "Emit", emitItem.getTask()));
        steps.add(new TaskItem(taskName + "Result", new Task().withListenTask(listenTask)));
        return new TaskItem(taskName, new Task().withDoTask(new DoTask().withDo(steps)));
    }

    /**
     * Extract the next-state name from a 0.8 switch condition that may carry either a
     * transition or an end marker. A transition wins; otherwise {@code end} maps to "end".
     */
    protected static String transitionName(Transition t, io.serverlessworkflow.api.end.End end) {
        if (t != null && t.getNextState() != null) return t.getNextState();
        if (end != null) return "end";
        return "TODO";
    }

    /**
     * Derive a 1.0 FlowDirective from the transition/end fields of a 0.8 state.
     *
     * Rules:
     *   - transition present → FlowDirective pointing to the next state name
     *   - end present        → FlowDirectiveEnum.END
     *   - neither            → null (no then emitted; runtime falls through to the next task)
     *
     * When neither field is set and the state is not the terminal node (rare but valid in 0.8),
     * the generated 1.0 workflow will fall through to the next task in the do list, which matches
     * the default 0.8 sequential behaviour only if the state is listed in order.  A warning is
     * emitted so the user can verify the output.
     */
    public static FlowDirective resolveThen(String stateName, DefaultState state) {
        if (state.getTransition() != null && state.getTransition().getNextState() != null) {
            return new FlowDirective().withString(state.getTransition().getNextState());
        }
        if (state.getEnd() != null) {
            return new FlowDirective().withFlowDirectiveEnum(FlowDirectiveEnum.END);
        }
        // Neither transition nor end — emit a warning; fall-through is implicit in 1.0
        log.warn("State '{}' has no transition or end; no 'then' directive will be set. "
                + "Verify that sequential fall-through in the 1.0 do list is correct.", stateName);
        ReportCollector.get().addIssue(Severity.WARNING, Category.state_transformation,
                "states[" + stateName + "].transition",
                "State has no transition or end; no 'then' directive was emitted. "
                        + "Verify that sequential fall-through in the 1.0 do list is correct.",
                null, null,
                "Set the correct next state or end condition if fall-through is not intended.");
        return null;
    }

    /**
     * Convert a human-readable condition name like "Applicant is adult"
     * into a valid camelCase identifier like "applicantIsAdult" for use as a YAML key.
     */
    protected static String toIdentifier(String name) {
        String[] words = name.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String word = words[i].replaceAll("[^a-zA-Z0-9]", "");
            if (word.isEmpty()) continue;
            if (i == 0) {
                sb.append(word.toLowerCase());
            } else {
                sb.append(Character.toUpperCase(word.charAt(0)));
                sb.append(word.substring(1).toLowerCase());
            }
        }
        return sb.isEmpty() ? "case" : sb.toString();
    }

    /**
     * Normalise a condition expression for use in a 1.0 when clause.
     * The 1.0 spec supports (and encourages) ${ } wrappers, so they are preserved as-is.
     * If the expression is not wrapped, it is returned trimmed.
     */
    protected static String stripExpressionWrapper(String expression) {
        return expression.trim();
    }

    public static void printUsage() {
        log.info("Usage: ows-migrate <input-file> [-o <output-file>] [-f yaml|json] [-n <namespace>] [--strict true|false] [--report-format json|markdown]");
        log.info("Convert a CNCF Serverless Workflow spec 0.8 document to 1.0.");
        log.info("");
        log.info("  -o, --output           Output file path (default: <input-stem>-migrated.yaml)");
        log.info("  -f, --format           Output format: yaml or json (default: yaml)");
        log.info("  -n, --namespace        Namespace in the 1.0 document header (default: default)");
        log.info("  -r, --report           Report file path (default: <input-stem>-report.json|md)");
        log.info("      --report-format    Report format: json or markdown (default: json)");
        log.info("      --strict           Treat warnings as failures; exit with code 1 if any warnings occur (default: false)");
    }

    /**
     * Returns true when the path has a .yaml or yml etension extension.
     */
    public static boolean isYaml(Path path) {
        if (path == null) return false;
        String name = path.getFileName().toString().toLowerCase();
        return name.endsWith(".yaml") || name.endsWith(".yml");
    }

    /**
     * Build a map of event-definition name → CloudEvent type string
     * from the workflow's top-level events block.
     * Used by handleListen() to resolve eventRef names to CloudEvent types.
     */
    public static Map<String, String> buildEventTypeMap(io.serverlessworkflow.api.Workflow src) {
        Map<String, String> map = new HashMap<>();
        if (src.getEvents() == null || src.getEvents().getEventDefs() == null) {
            return map;
        }
        for (EventDefinition def : src.getEvents().getEventDefs()) {
            if (def.getName() != null) {
                // Use the declared CloudEvent type if present, otherwise fall back to the name
                String type = def.getType() != null ? def.getType() : def.getName();
                map.put(def.getName(), type);
            }
        }
        return map;
    }

}
