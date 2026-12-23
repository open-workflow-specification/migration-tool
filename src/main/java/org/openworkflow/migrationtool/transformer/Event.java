package org.openworkflow.migrationtool.transformer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

// 0.8
import io.serverlessworkflow.api.actions.Action;
import io.serverlessworkflow.api.events.OnEvents;
import io.serverlessworkflow.api.filters.EventDataFilter;
import io.serverlessworkflow.api.states.EventState;

// 1.0
import io.serverlessworkflow.api.types.AllEventConsumptionStrategy;
import io.serverlessworkflow.api.types.AnyEventConsumptionStrategy;
import io.serverlessworkflow.api.types.DoTask;
import io.serverlessworkflow.api.types.EventFilter;
import io.serverlessworkflow.api.types.EventProperties;
import io.serverlessworkflow.api.types.Export;
import io.serverlessworkflow.api.types.ExportAs;
import io.serverlessworkflow.api.types.FlowDirective;
import io.serverlessworkflow.api.types.ListenTask;
import io.serverlessworkflow.api.types.ListenTaskConfiguration;
import io.serverlessworkflow.api.types.ListenTo;
import io.serverlessworkflow.api.types.Output;
import io.serverlessworkflow.api.types.OutputAs;
import io.serverlessworkflow.api.types.Set;
import io.serverlessworkflow.api.types.SetTask;
import io.serverlessworkflow.api.types.Task;
import io.serverlessworkflow.api.types.TaskItem;

public class Event {
    /**
     * Convert a 0.8 event state to a 1.0 {@code do} task that waits for the events and then runs
     * the actions of the {@code onEvents} entries whose events arrived.
     *
     * <pre>
     * &lt;State&gt;:
     *   do:
     *   - &lt;State&gt;Listen:   listen (read: envelope)   output.as = {events: ., state: $input}
     *                                                 export.as = $output.events   (events kept in $context)
     *   - &lt;State&gt;Restore:  set "${ .state }"          the state data again
     *   - &lt;eventRef&gt;:      do, if any received event matches   (one group per onEvents entry)
     *       - mergeEvents:  set  state data with the matching events merged in (0.8 event data merge)
     *       - actions...
     * </pre>
     *
     * Verified on SDK 8: a listen task outputs the received events, replacing the data; inside a
     * listen {@code foreach} the state data is not visible and the loop variable is {@code $item},
     * not {@code .item}. Waiting in a {@code do} and keeping the events in {@code $context} avoids both.
     *
     * exclusive mapping:
     *   true  (default) → any:  the first matching event triggers the state; each group runs only if
     *                           an event of one of its eventRefs was received
     *   false           → all:  every listed event must arrive; all groups run
     *
     * The CloudEvent type is resolved from the workflow's event definitions; if there is none the
     * eventRef name itself is used as the type.
     *
     * 0.8 merges each consumed event's payload into the state data; {@code eventDataFilter.data} picks
     * part of the payload, {@code toStateData} the target, {@code useData: false} skips it. The filter
     * is applied to the payload only (0.8's default {@code dataOnly: true}).
     */
    public static TaskItem handleEvent(
            String name,
            EventState state,
            Map<String, String> eventTypeByName,
            String namespace) {
        return handleEventFunction(name, state, eventTypeByName, namespace);
    }

    protected static TaskItem handleEventFunction(
            String name,
            EventState state,
            Map<String, String> eventTypeByName,
            String namespace) {

        List<EventFilter> filters = new ArrayList<>();
        List<TaskItem> groups = new ArrayList<>();
        boolean exclusive = state.isExclusive();

        if (state.getOnEvents() != null) {
            for (OnEvents onEvent : state.getOnEvents()) {
                List<String> eventRefs = onEvent.getEventRefs() != null
                        ? onEvent.getEventRefs() : Collections.emptyList();
                List<Action> actions = onEvent.getActions() != null
                        ? onEvent.getActions() : Collections.emptyList();

                // Collect listen filters — one filter per eventRef
                List<String> cloudEventTypes = new ArrayList<>();
                for (String eventRef : eventRefs) {
                    String cloudEventType = eventTypeByName.getOrDefault(eventRef, eventRef);
                    cloudEventTypes.add(cloudEventType);
                    filters.add(new EventFilter().withWith(new EventProperties().withType(cloudEventType)));
                }

                EventDataFilter dataFilter = onEvent.getEventDataFilter();
                boolean mergesData = !cloudEventTypes.isEmpty() && DataFlow.mergesEventData(dataFilter);
                if (actions.isEmpty() && !mergesData) {
                    continue; // nothing to run or merge for this entry
                }

                List<TaskItem> groupItems = new ArrayList<>();
                if (mergesData) {
                    groupItems.add(setTask("mergeEvents", DataFlow.eventMergeExpression(cloudEventTypes, dataFilter)));
                }
                for (Action action : actions) {
                    groupItems.add(util.convertAction(action, namespace, eventTypeByName, true));
                }

                String groupName = eventRefs.isEmpty() ? "onEvent" : util.toIdentifier(eventRefs.get(0));
                DoTask groupTask = new DoTask().withDo(groupItems);
                if (exclusive && !cloudEventTypes.isEmpty()) {
                    // run this group only when an event of one of its eventRefs was received
                    groupTask.withIf(DataFlow.receivedGuard(cloudEventTypes));
                }
                // exclusive=false: all events have arrived, so every group runs
                groups.add(new TaskItem(groupName, new Task().withDoTask(groupTask)));
            }
        }

        ListenTo listenTo = exclusive
                ? new ListenTo().withAnyEventConsumptionStrategy(new AnyEventConsumptionStrategy().withAny(filters))
                : new ListenTo().withAllEventConsumptionStrategy(new AllEventConsumptionStrategy().withAll(filters));

        ListenTask listenTask = new ListenTask()
                .withListen(new ListenTaskConfiguration()
                        .withTo(listenTo)
                        .withRead(ListenTaskConfiguration.ListenAndReadAs.ENVELOPE));
        // a listen task outputs the received events; carry the state data across the wait too
        listenTask.setOutput(new Output().withAs(new OutputAs().withString("${ {events: ., state: $input} }")));
        listenTask.setExport(new Export().withAs(new ExportAs().withString("${ $output.events }")));

        List<TaskItem> steps = new ArrayList<>();
        steps.add(new TaskItem(name + "Listen", new Task().withListenTask(listenTask)));
        steps.add(setTask(name + "Restore", "${ .state }"));
        steps.addAll(groups);

        DoTask stateTask = new DoTask().withDo(steps);
        if (state.getStateDataFilter() != null) {
            DataFlow.applyStateFilter(stateTask, state.getStateDataFilter().getInput(),
                    state.getStateDataFilter().getOutput());
        }
        FlowDirective then = util.resolveThen(name, state);
        if (then != null) {
            stateTask.withThen(then);
        }
        return new TaskItem(name, new Task().withDoTask(stateTask));
    }

    /** A {@code set} task whose value is a runtime expression (1.0 allows a string instead of a map). */
    private static TaskItem setTask(String name, String expression) {
        return new TaskItem(name, new Task().withSetTask(new SetTask().withSet(new Set().withString(expression))));
    }
}
