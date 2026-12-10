package org.openworkflow.migrationtool;

import java.util.Map;

/**
 * Registry of defects the example suite has found but that are not fixed yet.
 *
 * <p>Each entry is a <em>strict expected failure</em>: the check is still executed and is expected
 * to fail. If it unexpectedly passes, the test fails with a request to delete the entry, so this
 * list cannot silently go stale once a defect is fixed.
 *
 * <p>Use {@link #WILDCARD} to mark a check as failing for every example.
 */
final class KnownIssues {

    static final String WILDCARD = "*";

    // ---- migration (0.8 -> 1.0) check ids ----------------------------------------------------
    static final String SEMVER = "document.version is semver";
    static final String TOOL_VALIDATOR = "output passes OutputValidator";
    static final String NO_PLACEHOLDERS = "output has no placeholders";
    static final String STATE_COUNT = "every 0.8 state is migrated";
    static final String TRANSITIONS = "every transition target exists";
    static final String NO_REPORT_ERRORS = "report has no errors";

    // ---- 1.0 example check ids ---------------------------------------------------------------
    static final String SDK_READS_V10 = "SDK reads 1.0 example";
    static final String VALIDATOR_ACCEPTS_V10 = "OutputValidator accepts 1.0 example";

    private static final String SUBFLOW_ACTION =
            "Actions with `subFlowRef`/`eventRef` have no functionRef; util emits a placeholder "
                    + "`set: {_warning: ...}` task instead of a `run: workflow` / emit+listen.";
    private static final String UPSTREAM_PT2W =
            "UPSTREAM EXAMPLE BUG: the 0.8 README uses duration `PT2W`, which is not valid "
                    + "ISO-8601 (should be `P2W`). The tool correctly rejects it and reports an error.";

    private static final Map<String, Map<String, String>> V08 = Map.of(
            NO_PLACEHOLDERS,
            Map.ofEntries(
                    Map.entry("applicant-request-decision-example.yaml", SUBFLOW_ACTION),
                    Map.entry("async-subflow-invocation-example.yaml", SUBFLOW_ACTION),
                    Map.entry("car-vitals-checks-1.yaml", SUBFLOW_ACTION),
                    Map.entry("event-based-service-invocation.yaml", SUBFLOW_ACTION),
                    Map.entry("event-based-transitions-example.json", SUBFLOW_ACTION),
                    Map.entry("online-food-ordering-1.yaml", SUBFLOW_ACTION),
                    Map.entry("parallel-execution-example.yaml", SUBFLOW_ACTION),
                    Map.entry("perform-customer-credit-check-example.yaml", SUBFLOW_ACTION),
                    Map.entry("provision-orders-example.yaml", SUBFLOW_ACTION)),
            STATE_COUNT,
            Map.of("book-lending.yaml", UPSTREAM_PT2W),
            TRANSITIONS,
            Map.of("book-lending.yaml", UPSTREAM_PT2W
                    + " The state 'Sleep two weeks' is therefore dropped, and the README also "
                    + "references an undefined state 'Cancel Request'."),
            NO_REPORT_ERRORS,
            Map.of("book-lending.yaml", UPSTREAM_PT2W));

    private static final String SDK_LAGS =
            "Example uses a construct added in spec 1.1.0 (e.g. inline `for.in` array, container "
                    + "`stdin`/`arguments`/`pullPolicy`, `catch.then`) that the JSON schema bundled "
                    + "in SDK 7.25.0.Final does not know.";
    private static final String VALIDATOR_FOR_IN =
            "OutputValidator requires `for.in` to be a non-blank string; the spec allows an inline array.";
    private static final String VALIDATOR_LISTEN_ONE =
            "OutputValidator requires `listen.to` to hold any|all; the spec also allows `one`.";
    private static final String VALIDATOR_LISTEN_ANY_EMPTY =
            "OutputValidator rejects an empty `listen.to.any`; the spec allows it when `until` is used.";

    private static final Map<String, Map<String, String>> V10 = Map.of(
            SDK_READS_V10,
            Map.of(
                    "for-inline-array.yaml", SDK_LAGS,
                    "for-inline-primitive-array.yaml", SDK_LAGS,
                    "run-container-stdin-and-arguments.yaml", SDK_LAGS,
                    "run-container-with-pull-policy.yaml", SDK_LAGS,
                    "run-script-with-stdin-and-arguments.yaml", SDK_LAGS,
                    "run-shell-external-script.yaml", SDK_LAGS,
                    "run-shell-stdin-and-arguments.yaml", SDK_LAGS,
                    "try-catch-then-directive.yaml", SDK_LAGS),
            VALIDATOR_ACCEPTS_V10,
            Map.of(
                    "for-inline-array.yaml", VALIDATOR_FOR_IN,
                    "for-inline-primitive-array.yaml", VALIDATOR_FOR_IN,
                    "for.yaml", VALIDATOR_LISTEN_ONE,
                    "listen-to-one.yaml", VALIDATOR_LISTEN_ONE,
                    "listen-to-any.yaml", VALIDATOR_LISTEN_ANY_EMPTY,
                    "listen-to-any-forever-foreach.yaml", VALIDATOR_LISTEN_ANY_EMPTY,
                    "listen-to-any-until-condition.yaml", VALIDATOR_LISTEN_ANY_EMPTY,
                    "set-expression.yaml",
                    "OutputValidator requires `set` to be an object; the spec allows an expression string.",
                    "wait-duration-iso8601.yaml",
                    "OutputValidator requires `wait` to be an object; the spec allows an ISO-8601 string."));

    private KnownIssues() {}

    /** @return the registered reason, or {@code null} if this check is not a known failure. */
    static String reason08(String check, String fileName) {
        return reason(V08, check, fileName);
    }

    /** @return the registered reason, or {@code null} if this check is not a known failure. */
    static String reason10(String check, String fileName) {
        return reason(V10, check, fileName);
    }

    private static String reason(Map<String, Map<String, String>> m, String check, String file) {
        Map<String, String> files = m.getOrDefault(check, Map.of());
        return files.getOrDefault(file, files.get(WILDCARD));
    }
}
