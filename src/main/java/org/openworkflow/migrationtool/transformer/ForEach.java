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
import io.serverlessworkflow.api.states.ForEachState;

// 1.0
import io.serverlessworkflow.api.types.FlowDirective;
import io.serverlessworkflow.api.types.ForTask;
import io.serverlessworkflow.api.types.ForTaskConfiguration;
import io.serverlessworkflow.api.types.Task;
import io.serverlessworkflow.api.types.TaskItem;

public class ForEach {
    private static final Logger log = LoggerFactory.getLogger(ForEach.class);
    /**
     * Convert a 0.8 forEach state to a 1.0 for task.
     *
     * Field mapping:
     *   inputCollection  → for.in   (the collection expression to iterate over)
     *   iterationParam   → for.each (the variable name bound to each item; defaults to "item")
     *   actions          → do       (converted to call tasks via util.convertAction)
     *
     * outputCollection and batchSize have no direct 1.0 equivalents and are logged as warnings.
     */
    public static TaskItem handleForEach(String name, ForEachState state, String namespace,
            Map<String, String> eventTypeByName) {
        return handleForEachFunction(name, state, namespace, eventTypeByName);
    }

    protected static TaskItem handleForEachFunction(String name, ForEachState state, String namespace,
            Map<String, String> eventTypeByName) {
        String in = state.getInputCollection() != null ? state.getInputCollection() : "${ .[] }";
        String each = state.getIterationParam() != null ? state.getIterationParam() : "item";
        String variable = LoopVariable.identifier(each);
        if (variable == null) {
            variable = "item";
            ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature,
                    "states[" + name + "].iterationParam",
                    "iterationParam is not a usable loop variable name; 'item' was used instead.",
                    each, "item", "Check the loop variable references inside the forEach actions.");
        } else if (!variable.equals(each)) {
            ReportCollector.get().addIssue(Severity.INFO, Category.state_transformation,
                    "states[" + name + "].iterationParam",
                    "iterationParam was written as an expression; it was reduced to the variable name '"
                            + variable + "'.",
                    each, variable, null);
        }
        each = variable;

        log.info("Converting forEach state '{}' (in={}, each={})", name, in, each);

        if (state.getOutputCollection() != null) {
            log.warn("forEach state '{}': outputCollection has no 1.0 equivalent; value '{}' will be dropped.",
                    name, state.getOutputCollection());
            ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature,
                    "states[" + name + "].outputCollection",
                    "outputCollection has no 1.0 equivalent and will be dropped.",
                    state.getOutputCollection(), null,
                    "Manually implement output collection logic if required.");
        }
        if (state.getBatchSize() > 0) {
            log.warn("forEach state '{}': batchSize has no 1.0 equivalent; value {} will be dropped.",
                    name, state.getBatchSize());
            ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature,
                    "states[" + name + "].batchSize",
                    "batchSize has no 1.0 equivalent and will be dropped.",
                    String.valueOf(state.getBatchSize()), null,
                    "Manually implement batching logic if required.");
        }

        List<Action> actions = state.getActions() != null
                ? state.getActions() : Collections.emptyList();

        List<TaskItem> doItems = new ArrayList<>();
        for (Action action : actions) {
            rewriteLoopVariable(name, action, each);
            doItems.add(util.convertAction(action, namespace, eventTypeByName));
        }

        ForTaskConfiguration forCfg = new ForTaskConfiguration()
                .withEach(each)
                .withIn(in);

        ForTask forTask = new ForTask()
                .withFor(forCfg)
                .withDo(doItems);

        FlowDirective then = util.resolveThen(name, state);
        if (then != null) {
            forTask.withThen(then);
        }

        return new TaskItem(name, new Task().withForTask(forTask));
    }

    /**
     * In 0.8 the loop parameter is read as {@code .each}; in 1.0 it is the variable {@code $each}.
     * Rewrites the action's argument, event data and condition expressions in place.
     */
    private static void rewriteLoopVariable(String stateName, Action action, String each) {
        LoopVariable.Count count = new LoopVariable.Count();
        if (action.getFunctionRef() != null && action.getFunctionRef().getArguments() != null) {
            action.getFunctionRef().setArguments(
                    LoopVariable.rewrite(action.getFunctionRef().getArguments(), each, count));
        }
        if (action.getEventRef() != null && action.getEventRef().getData() != null) {
            action.getEventRef().setData(LoopVariable.rewrite(action.getEventRef().getData(), each, count));
        }
        if (action.getCondition() != null) {
            action.setCondition(LoopVariable.rewrite(action.getCondition(), each, count));
        }
        if (count.value > 0) {
            String actionName = action.getName() != null ? action.getName()
                    : action.getFunctionRef() != null && action.getFunctionRef().getRefName() != null
                            ? action.getFunctionRef().getRefName() : "action";
            ReportCollector.get().addIssue(Severity.INFO, Category.state_transformation,
                    "states[" + stateName + "].action(" + actionName + ")",
                    "forEach loop variable: " + count.value + " reference(s) to '." + each
                            + "' were rewritten to '$" + each + "' (a 1.0 loop variable is not a field of the data).",
                    "." + each, "$" + each, null);
        }
    }
}
