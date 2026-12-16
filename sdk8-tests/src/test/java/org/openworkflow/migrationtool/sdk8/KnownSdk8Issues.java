package org.openworkflow.migrationtool.sdk8;

import java.util.Map;

/**
 * Understood failures on SDK 8, keyed by stage then file name. Each is asserted to still fail (see
 * {@link Checks}), so an entry that starts passing turns the suite red until it is removed.
 */
final class KnownSdk8Issues {

    static final String BUILDS = "builds a definition";

    private static final String EXTERNAL_FUNCTIONS =
            "The 0.8 workflow keeps its function definitions in an external file. The tool does not "
                    + "read it, so `call: <name>` has no `use.functions` entry (reported as a WARNING).";
    private static final String SPLIT_EXAMPLE =
            "UPSTREAM EXAMPLE: this README part calls functions that are only defined in part 1 "
                    + "(`orderfunctions.yml`, external), so it cannot stand alone.";
    private static final String UPSTREAM_NAME_MISMATCH =
            "UPSTREAM EXAMPLE BUG: an action calls a function name that is not defined in the "
                    + "workflow's own `functions` list. Correctly left unresolved by the tool.";
    private static final String EXPRESSION_FUNCTION =
            "A 0.8 `expression` function has no static 1.0 equivalent; it is reported and not "
                    + "emitted, so the `call` is unresolved.";
    private static final String ASYNCAPI_FUNCTION =
            "A 0.8 `asyncapi` function cannot be emitted statically (a 1.0 asyncapi call needs a "
                    + "message or subscription). Also UPSTREAM: 'Banking Service - Smaller Tx' is "
                    + "called but defined as 'Banking Service - Smaller T'.";

    private static final Map<String, Map<String, String>> ISSUES = Map.of(
            BUILDS,
            Map.ofEntries(
                    Map.entry("book-lending.yaml", EXTERNAL_FUNCTIONS),
                    Map.entry("online-food-ordering-1.yaml", EXTERNAL_FUNCTIONS),
                    Map.entry("reusing-function-and-event-definitions.yaml", EXTERNAL_FUNCTIONS),
                    Map.entry("online-food-ordering-2.yaml", SPLIT_EXAMPLE),
                    Map.entry("online-food-ordering-3.yaml", SPLIT_EXAMPLE),
                    Map.entry("new-patient-onboarding.json", UPSTREAM_NAME_MISMATCH),
                    Map.entry("perform-customer-credit-check-example.yaml", UPSTREAM_NAME_MISMATCH),
                    Map.entry("car-vitals-checks-2.yaml", UPSTREAM_NAME_MISMATCH),
                    Map.entry("filling-a-glass-of-water.yaml", EXPRESSION_FUNCTION),
                    Map.entry("process-transactions.yaml", ASYNCAPI_FUNCTION)));

    private KnownSdk8Issues() {}

    static String reason(String stage, String file) {
        return ISSUES.getOrDefault(stage, Map.of()).get(file);
    }
}
