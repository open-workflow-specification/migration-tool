package org.openworkflow.migrationtool.transformer;

import org.openworkflow.migrationtool.report.MigrationReport.Category;
import org.openworkflow.migrationtool.report.MigrationReport.Severity;
import org.openworkflow.migrationtool.report.ReportCollector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

// 0.8
import io.serverlessworkflow.api.actions.Action;
import io.serverlessworkflow.api.states.CallbackState;

// 1.0
import io.serverlessworkflow.api.types.AnyEventConsumptionStrategy;
import io.serverlessworkflow.api.types.DoTask;
import io.serverlessworkflow.api.types.EventFilter;
import io.serverlessworkflow.api.types.EventProperties;
import io.serverlessworkflow.api.types.FlowDirective;
import io.serverlessworkflow.api.types.ListenTask;
import io.serverlessworkflow.api.types.ListenTaskConfiguration;
import io.serverlessworkflow.api.types.ListenTo;
import io.serverlessworkflow.api.types.Output;
import io.serverlessworkflow.api.types.OutputAs;
import io.serverlessworkflow.api.types.SwitchCase;
import io.serverlessworkflow.api.types.SwitchItem;
import io.serverlessworkflow.api.types.SwitchTask;
import io.serverlessworkflow.api.types.Task;
import io.serverlessworkflow.api.types.TaskItem;

public class Callback {
    private static final Logger log = LoggerFactory.getLogger(Callback.class);

    /**
     * Convert a 0.8 callback state to a 1.0 {@code do} task: run the action, wait for the callback
     * event, then go to the next state.
     *
     * <pre>
     * &lt;State&gt;:
     *   do:
     *   - action                   call; its result is merged into the state data
     *   - &lt;State&gt;Listen:           listen (read: envelope)   output.as = state data with the event payload merged in
     *   - &lt;State&gt;Route:            switch                 callbackReceived → next state, default → end
     * </pre>
     *
     * The eventRef is resolved against the workflow's event definitions to get the CloudEvent type;
     * without a definition the eventRef name is used as the type.
     *
     * Verified on SDK 8: a listen task outputs the received events (an array), replacing the data, so
     * the state data is carried across the wait in {@code output.as}. 0.8 merges the event payload
     * into the state data ({@code eventDataFilter}: {@code data}, {@code toStateData}, {@code useData});
     * the listen task's {@code output.as} does that. Because the switch then sees the state data
     * rather than the CloudEvent, the type is already guaranteed by the listen filter and the switch
     * only routes.
     *
     * Transition target resolution:
     *   - If the state has a transition, then → the named next state.
     *   - If the state has an end marker, then → "end".
     *   - Otherwise a "TODO" placeholder is emitted with a warning.
     */
    public static TaskItem handleCallback(String name,CallbackState state,Map<String, String> eventTypeByName,
            String namespace) {
        return handleCallbackFunction(name, state, eventTypeByName, namespace);
    }

    protected static TaskItem handleCallbackFunction(
            String name,
            CallbackState state,
            Map<String, String> eventTypeByName,
            String namespace) {

        List<TaskItem> steps = new ArrayList<>();

        ReportCollector.get().addManualTask("high",
                "Review callback state transformation",
                "Callback state '" + name + "' was split into an outgoing call, "
                        + "a listen task, and a conditional switch. Verify the converted "
                        + "flow matches the original callback semantics.",
                "states[" + name + "]");

        // ----------------------------------------------------------------
        // Step 1 — outgoing action (optional)
        // ----------------------------------------------------------------
        Action action = state.getAction();
        if (action != null) {
            steps.add(util.convertAction(action, namespace, eventTypeByName, true));
        }

        // ----------------------------------------------------------------
        // Step 2 — listen for the callback event
        // ----------------------------------------------------------------
        String eventRef = state.getEventRef() != null ? state.getEventRef() : "callbackEvent";
        String cloudEventType = eventTypeByName.getOrDefault(eventRef, eventRef);

        EventFilter filter = new EventFilter()
                .withWith(new EventProperties().withType(cloudEventType));

        ListenTo listenTo = new ListenTo()
                .withAnyEventConsumptionStrategy(
                        new AnyEventConsumptionStrategy()
                                .withAny(Collections.singletonList(filter)));

        // read: envelope, so each received event is a full CloudEvent; output.as turns them into the state data
        ListenTask listenTask = new ListenTask()
                .withListen(new ListenTaskConfiguration()
                        .withTo(listenTo)
                        .withRead(ListenTaskConfiguration.ListenAndReadAs.ENVELOPE));
        listenTask.setOutput(new Output().withAs(new OutputAs().withString(
                DataFlow.listenMergeExpression(state.getEventDataFilter()))));

        steps.add(new TaskItem(name + "Listen", new Task().withListenTask(listenTask)));

        // ----------------------------------------------------------------
        // Step 3 — flow after the event
        // ----------------------------------------------------------------
        String transitionTarget = resolveTransition(name, state);

        // The listen filter already guarantees the event type, so the case always matches.
        SwitchCase callbackCase = new SwitchCase()
                .withWhen("${ true }")
                .withThen(new FlowDirective().withString(transitionTarget));

        // Default case: fallback — end the workflow segment (should not be reached in normal flow)
        SwitchCase defaultCase = new SwitchCase()
                .withThen(new FlowDirective().withString("end"));

        List<SwitchItem> switchItems = new ArrayList<>();
        switchItems.add(new SwitchItem("callbackReceived", callbackCase));
        switchItems.add(new SwitchItem("default", defaultCase));

        SwitchTask switchTask = new SwitchTask().withSwitch(switchItems);
        steps.add(new TaskItem(name + "Route", new Task().withSwitchTask(switchTask)));

        // ----------------------------------------------------------------
        // Wrap all steps in a do task keyed by the state name
        // ----------------------------------------------------------------
        DoTask doTask = new DoTask().withDo(steps);
        if (state.getStateDataFilter() != null) {
            DataFlow.applyStateFilter(doTask, state.getStateDataFilter().getInput(),
                    state.getStateDataFilter().getOutput());
        }
        return new TaskItem(name, new Task().withDoTask(doTask));
    }

    /**
     * Resolve the 1.0 flow-directive string from the 0.8 state's transition/end fields.
     */
    private static String resolveTransition(String stateName, CallbackState state) {
        if (state.getTransition() != null && state.getTransition().getNextState() != null) {
            return state.getTransition().getNextState();
        }
        if (state.getEnd() != null) {
            return "end";
        }
        log.warn("Callback state '{}' has no transition or end; emitting 'TODO' placeholder.", stateName);
        ReportCollector.get().addIssue(Severity.ERROR, Category.state_transformation,
                "states[" + stateName + "].transition",
                "Callback state has no transition or end; a 'TODO' placeholder was emitted.",
                null, null, "Set the correct next state or end condition.");
        return "TODO";
    }
}
