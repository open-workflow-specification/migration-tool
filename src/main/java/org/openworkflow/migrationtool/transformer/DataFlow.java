package org.openworkflow.migrationtool.transformer;

import io.serverlessworkflow.api.filters.ActionDataFilter;
import io.serverlessworkflow.api.filters.EventDataFilter;
import io.serverlessworkflow.api.types.Input;
import io.serverlessworkflow.api.types.InputFrom;
import io.serverlessworkflow.api.types.Output;
import io.serverlessworkflow.api.types.OutputAs;
import io.serverlessworkflow.api.types.TaskBase;
import io.serverlessworkflow.api.types.TaskItem;
import java.util.List;

/**
 * Reproduces 0.8's "accumulating state data" on 1.0.
 *
 * <p>In 0.8 every action result is merged into one state-data document, so later states still see
 * earlier data. In 1.0 a task's output simply becomes the next task's input, so without help the
 * earlier data is lost. A migrated {@code call} task therefore gets an {@code output.as} that
 * merges its result into {@code $input} (the data the task received) using the 0.8 merge rules:
 * objects merge key by key with the new value winning; arrays concatenate keeping unique elements.
 *
 * <p>The merge is written as a jq function inlined in the expression, since an expression cannot
 * reference a shared definition.
 */
public final class DataFlow {

    private DataFlow() {}

    /** The 0.8 merge rules as a jq function. A null new value merges nothing. */
    static final String MERGE_DEF =
            "def m($a; $b): "
                    + "if $b == null then $a "
                    + "elif ($a|type) == \"object\" and ($b|type) == \"object\" then "
                    + "reduce ($b|keys_unsorted[]) as $k ($a; "
                    + ".[$k] = (if has($k) then m(.[$k]; $b[$k]) else $b[$k] end)) "
                    + "elif ($a|type) == \"array\" and ($b|type) == \"array\" then "
                    + "reduce $b[] as $x ($a; if any(.[]; . == $x) then . else . + [$x] end) "
                    + "else $b end; ";

    /** Strip a surrounding {@code ${ }} so the expression can be embedded in another one. */
    static String unwrap(String expr) {
        String s = expr.trim();
        if (s.startsWith("${") && s.endsWith("}")) {
            return s.substring(2, s.length() - 1).trim();
        }
        return s;
    }

    /** Wrap a bare jq expression as a 1.0 runtime expression. */
    static String wrap(String expr) {
        String s = expr.trim();
        return s.startsWith("${") && s.endsWith("}") ? s : "${ " + s + " }";
    }

    private static boolean present(String s) {
        return s != null && !s.isBlank();
    }

    /** The {@code output.as} expression that merges a call result into the state data. */
    static String mergeExpression(ActionDataFilter f) {
        if (f != null && !f.isUseResults()) {
            return "${ $input }"; // 0.8: results are not merged at all
        }
        String results = f != null && present(f.getResults()) ? unwrap(f.getResults()) : ".";
        String target = f != null && present(f.getToStateData()) ? unwrap(f.getToStateData()) : null;
        if (target == null) {
            return "${ " + MERGE_DEF + "m($input; (" + results + ")) }";
        }
        return "${ " + MERGE_DEF + "(" + results + ") as $r | if $r == null then $input else $input | ("
                + target + ") |= m(.; $r) end }";
    }

    /** Make a migrated call task merge its result into the state data. */
    static void applyMerge(TaskItem callItem, ActionDataFilter filter) {
        Object task = callItem.getTask().getCallTask() != null ? callItem.getTask().getCallTask().get() : null;
        if (task instanceof TaskBase base) {
            base.setOutput(new Output().withAs(new OutputAs().withString(mergeExpression(filter))));
        }
    }

    /** Apply a state-level filter: {@code input} selects the data the state starts with, {@code output} what it returns. */
    static void applyStateFilter(TaskBase task, String input, String output) {
        if (present(input)) {
            task.setInput(new Input().withFrom(new InputFrom().withString(wrap(input))));
        }
        if (present(output)) {
            task.setOutput(new Output().withAs(new OutputAs().withString(wrap(output))));
        }
    }

    // ---- event data -------------------------------------------------------------------------
    //
    // In 0.8 the payload of a consumed event is merged into the state data (eventDataFilter picks
    // the part with `data` and the target with `toStateData`; `useData: false` skips it). In 1.0 a
    // listen task outputs the received events instead, so the state data is carried across the
    // wait in `output.as` and the events are kept in `$context` (see Event). The filter is applied
    // to the payload only, which is the 0.8 default (`dataOnly: true`).

    /** A jq string literal. */
    static String jqString(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** jq test, with a CloudEvent as {@code .}, true when its type is one of {@code types}. */
    static String typeTest(List<String> types) {
        return types.stream().map(t -> ".type == " + jqString(t)).collect(java.util.stream.Collectors.joining(" or "));
    }

    /** True when some received event in {@code $context} has one of the given types. */
    static String receivedGuard(List<String> types) {
        return "${ any($context[]; " + typeTest(types) + ") }";
    }

    /** True when 0.8 merges the event payload into the state data ({@code useData}, default true). */
    static boolean mergesEventData(EventDataFilter f) {
        return f == null || f.isUseData();
    }

    /** jq update that merges the event {@code $e} into the accumulator {@code .}. */
    private static String mergeOneEvent(EventDataFilter f) {
        String data = f != null && present(f.getData()) ? unwrap(f.getData()) : ".";
        String target = f != null && present(f.getToStateData()) ? unwrap(f.getToStateData()) : null;
        if (target == null) {
            return "m(.; ($e.data | (" + data + ")))";
        }
        return "($e.data | (" + data + ")) as $r | if $r == null then . else (" + target
                + ") |= m(.; $r) end";
    }

    /**
     * Expression for the state data (as {@code .}) with the received events of the given types
     * (in {@code $context}) merged in. Only call when {@link #mergesEventData} is true.
     */
    static String eventMergeExpression(List<String> types, EventDataFilter f) {
        return "${ " + MERGE_DEF + "reduce ($context[] | select(" + typeTest(types) + ")) as $e (.; "
                + mergeOneEvent(f) + ") }";
    }

    /**
     * {@code output.as} for a listen task whose input is the state data ({@code $input}) and whose
     * output would be the received events ({@code .}): the state data with the events merged in.
     */
    static String listenMergeExpression(EventDataFilter f) {
        if (!mergesEventData(f)) {
            return "${ $input }";
        }
        return "${ " + MERGE_DEF + ". as $events | reduce $events[] as $e ($input; " + mergeOneEvent(f) + ") }";
    }
}
