package org.openworkflow.migrationtool;

import static org.junit.jupiter.api.Assertions.fail;

/** Runs a check that is allowed to be registered as a known (expected) failure. */
final class Checks {

    @FunctionalInterface
    interface Check {
        void run() throws Exception;
    }

    private Checks() {}

    /**
     * Executes {@code check}. When {@code knownReason} is non-null the check <b>must</b> fail
     * (strict expected-failure); when it is null the check must pass.
     */
    static void run(String name, String file, String knownReason, Check check) throws Exception {
        Throwable failure = null;
        try {
            check.run();
        } catch (AssertionError | Exception e) {
            failure = e;
        }

        if (knownReason == null) {
            if (failure instanceof Exception ex) throw ex;
            if (failure instanceof AssertionError ae) throw ae;
            return;
        }
        if (failure == null) {
            fail("Known issue appears FIXED for '" + name + "' on " + file
                    + ". Remove it from KnownIssues.\n  Was registered as: " + knownReason);
        }
        // expected failure -> test passes (still visible via KnownIssues)
    }
}
