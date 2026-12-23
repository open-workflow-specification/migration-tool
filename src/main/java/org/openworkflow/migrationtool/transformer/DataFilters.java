package org.openworkflow.migrationtool.transformer;

import io.serverlessworkflow.api.filters.ActionDataFilter;
import io.serverlessworkflow.api.filters.EventDataFilter;
import io.serverlessworkflow.api.filters.StateDataFilter;
import java.util.ArrayList;
import java.util.List;
import org.openworkflow.migrationtool.report.MigrationReport.Category;
import org.openworkflow.migrationtool.report.MigrationReport.Severity;
import org.openworkflow.migrationtool.report.ReportCollector;

/**
 * Reporting for 0.8 data filters ({@code stateDataFilter}, {@code actionDataFilter},
 * {@code eventDataFilter}). Exactly one report entry is written per non-empty filter:
 * an INFO when it was migrated (see {@link DataFlow}), a WARNING when it was not or only partly.
 *
 * <p>A filter that is not migrated changes the data the workflow sees, so dropping it silently
 * would give a workflow that runs but behaves differently.
 */
public final class DataFilters {

    private DataFilters() {}

    /** @param migrated true when the state's filter was mapped to {@code input.from} / {@code output.as} */
    public static void reportState(String stateName, StateDataFilter f, boolean migrated) {
        if (f == null) {
            return;
        }
        String original = fields("input", f.getInput(), "output", f.getOutput());
        String location = "states[" + stateName + "].stateDataFilter";
        if (migrated) {
            info(location, original, "Migrated to input.from / output.as on the state's task.");
        } else {
            warn(location, original,
                    "Data filter was not migrated, so the data seen by the workflow may differ from 0.8.",
                    "Use `input.from` / `output.as` on the migrated task.");
        }
    }

    /**
     * @param merged true when the action became a call task whose result is merged into the state
     *               data (see {@link DataFlow}); then {@code results}/{@code toStateData}/{@code useResults}
     *               are migrated and only {@code fromStateData} is not
     */
    public static void reportAction(String actionName, ActionDataFilter f, boolean merged) {
        if (f == null) {
            return;
        }
        String original = fields("fromStateData", f.getFromStateData(), "results", f.getResults(),
                "toStateData", f.getToStateData(), "useResults", f.isUseResults() ? null : "false");
        String location = "action(" + actionName + ").actionDataFilter";
        if (merged && isBlank(f.getFromStateData())) {
            info(location, original, "Migrated: the result is merged into the state data by `output.as`.");
        } else if (merged) {
            warn(location, original,
                    "results/toStateData/useResults were migrated to `output.as`, but fromStateData was not, "
                            + "so the task's expressions still see all state data.",
                    "Adjust the task's expressions to read from the selected part of the data.");
        } else {
            warn(location, original,
                    "Data filter was not migrated, so the data seen by the workflow may differ from 0.8.",
                    "Use `output.as` on the call task; 1.0 does not merge results into the state data.");
        }
    }

    /** @param migrated true for event and callback states, whose event data is merged (see {@link DataFlow}) */
    public static void reportEvent(String location, EventDataFilter f, boolean migrated) {
        if (f == null) {
            return;
        }
        String original = fields("data", f.getData(), "toStateData", f.getToStateData(),
                "useData", f.isUseData() ? null : "false");
        if (migrated) {
            info(location + ".eventDataFilter", original,
                    "Migrated: the event payload is merged into the state data. The filter is applied to the "
                            + "payload only (0.8 `dataOnly: true`, the default).");
        } else {
            warn(location + ".eventDataFilter", original,
                    "Data filter was not migrated, so the data seen by the workflow may differ from 0.8.",
                    "Use `output.as` on the listen task; `toStateData` has no direct 1.0 equivalent.");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String fields(String... nameValuePairs) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < nameValuePairs.length; i += 2) {
            if (!isBlank(nameValuePairs[i + 1])) {
                parts.add(nameValuePairs[i] + ": " + nameValuePairs[i + 1]);
            }
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private static void info(String location, String original, String message) {
        if (original == null) {
            return; // an empty filter changes nothing
        }
        ReportCollector.get().addIssue(Severity.INFO, Category.state_transformation, location,
                message, original, null, null);
    }

    private static void warn(String location, String original, String message, String action) {
        if (original == null) {
            return;
        }
        ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature, location,
                message, original, null, action);
    }
}
