package org.openworkflow.migrationtool.sdk8;

import static org.junit.jupiter.api.Assertions.fail;

import org.opentest4j.TestAbortedException;

/** Runs a check that may be registered as a known (expected) failure. See {@code KnownSdk8Issues}. */
final class Checks {

    @FunctionalInterface
    interface Check {
        void run() throws Exception;
    }

    private Checks() {}

    /**
     * Executes {@code check}. When {@code knownReason} is non-null the check <b>must</b> fail;
     * if it unexpectedly passes the test fails, so the registry cannot silently go stale.
     */
    static void run(String name, String file, String knownReason, Check check) throws Exception {
        Throwable failure = null;
        try {
            check.run();
        } catch (TestAbortedException skipped) {
            throw skipped; // an unmet assumption is a skip, never a (known) failure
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
                    + ". Remove it from KnownSdk8Issues.\n  Was registered as: " + knownReason);
        }
    }
}
