package org.openworkflow.migrationtool.transformer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

// 0.8
import io.serverlessworkflow.api.actions.Action;
import io.serverlessworkflow.api.states.OperationState;

// 1.0
import io.serverlessworkflow.api.types.DoTask;
import io.serverlessworkflow.api.types.FlowDirective;
import io.serverlessworkflow.api.types.ForkTask;
import io.serverlessworkflow.api.types.ForkTaskConfiguration;
import io.serverlessworkflow.api.types.Task;
import io.serverlessworkflow.api.types.TaskItem;

public class Operation {
    private static final Logger log = LoggerFactory.getLogger(Operation.class);
    /**
     * Convert a 0.8 operation state to one or more 1.0 tasks.
     *
     * actionMode mapping:
     *   sequential (default) → each action becomes an individual call task wrapped in
     *                          a do task keyed by the state name, preserving execution order.
     *   parallel             → actions are placed as branches inside a fork task keyed by
     *                          the state name (compete: false — all branches must finish).
     *
     * Each action's functionRef becomes a call task:
     *   { "<refName>": { call: "<refName>", with: { <arguments> } } }
     */
    /** True when the state's {@code stateDataFilter} is mapped to the migrated task (sequential mode only). */
    public static boolean migratesStateFilter(OperationState state) {
        return state.getActionMode() != OperationState.ActionMode.PARALLEL;
    }

    public static TaskItem handleOperation(String name, OperationState state, String namespace,
            Map<String, String> eventTypeByName) {
        return handleOperationFunction(name, state, namespace, eventTypeByName);
    }

    protected static TaskItem handleOperationFunction(String name, OperationState state, String namespace,
            Map<String, String> eventTypeByName) {
        List<Action> actions = state.getActions() != null ? state.getActions() : Collections.emptyList();

        boolean parallel = state.getActionMode() == OperationState.ActionMode.PARALLEL;
        log.info("Converting operation state '{}' (actionMode={}, actions={})",
                name, parallel ? "parallel" : "sequential", actions.size());

        FlowDirective then = util.resolveThen(name, state);

        if (parallel) {
            // parallel → fork task; each action becomes its own branch
            List<TaskItem> branchItems = new ArrayList<>();
            for (Action action : actions) {
                TaskItem actionItem = util.convertAction(action, namespace, eventTypeByName);
                DoTask doTask =
                        new DoTask()
                                .withDo(Collections.singletonList(actionItem));
                String branchName = actionItem.getName() != null ? actionItem.getName() : "branch";
                branchItems.add(new TaskItem(branchName, new Task().withDoTask(doTask)));
            }
            ForkTaskConfiguration forkCfg = new ForkTaskConfiguration()
                    .withCompete(false)
                    .withBranches(branchItems);
            ForkTask forkTask = new ForkTask().withFork(forkCfg);
            if (then != null) {
                forkTask.withThen(then);
            }
            return new TaskItem(name, new Task().withForkTask(forkTask));
        }

        // sequential → do task containing each action as a call task in order
        List<TaskItem> actionItems = new ArrayList<>();
        for (Action action : actions) {
            actionItems.add(util.convertAction(action, namespace, eventTypeByName, true));
        }
        DoTask doTask =
                new DoTask().withDo(actionItems);
        if (state.getStateDataFilter() != null) {
            DataFlow.applyStateFilter(doTask, state.getStateDataFilter().getInput(),
                    state.getStateDataFilter().getOutput());
        }
        if (then != null) {
            doTask.withThen(then);
        }
        return new TaskItem(name, new Task().withDoTask(doTask));
    }
}
