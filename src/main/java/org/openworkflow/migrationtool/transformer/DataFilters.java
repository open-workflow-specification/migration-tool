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
 * 0.8 data filters ({@code stateDataFilter}, {@code actionDataFilter}, {@code eventDataFilter}).
 *
 * <p>These are not migrated yet. They change the data the workflow sees, so dropping one silently
 * would give a workflow that runs but behaves differently. Every filter that carries an
 * expression or path is therefore reported as a WARNING with its original content.
 */
public final class DataFilters {

    private DataFilters() {}

    public static void reportState(String stateName, StateDataFilter f) {
        if (f == null) {
            return;
        }
        report("states[" + stateName + "].stateDataFilter",
                fields("input", f.getInput(), "output", f.getOutput()),
                "Use `input.from` / `output.as` on the migrated task.");
    }

    public static void reportAction(String actionName, ActionDataFilter f) {
        if (f == null) {
            return;
        }
        report("action(" + actionName + ").actionDataFilter",
                fields("fromStateData", f.getFromStateData(), "results", f.getResults(),
                        "toStateData", f.getToStateData()),
                "Use `input.from` / `output.as` on the call task; `toStateData` has no direct 1.0 equivalent.");
    }

    public static void reportEvent(String location, EventDataFilter f) {
        if (f == null) {
            return;
        }
        report(location + ".eventDataFilter",
                fields("data", f.getData(), "toStateData", f.getToStateData()),
                "Use `output.as` on the listen task; `toStateData` has no direct 1.0 equivalent.");
    }

    private static String fields(String... nameValuePairs) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < nameValuePairs.length; i += 2) {
            if (nameValuePairs[i + 1] != null && !nameValuePairs[i + 1].isBlank()) {
                parts.add(nameValuePairs[i] + ": " + nameValuePairs[i + 1]);
            }
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private static void report(String location, String original, String action) {
        if (original == null) {
            return; // an empty filter changes nothing
        }
        ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature, location,
                "Data filter was not migrated, so the data seen by the workflow may differ from 0.8.",
                original, null, action);
    }
}
