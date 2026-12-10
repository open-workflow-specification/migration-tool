package org.openworkflow.migrationtool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openworkflow.migrationtool.report.ReportCollector;

/** Targeted tests for fixes surfaced by the spec example suite. */
class ConversionRegressionTest {

    @BeforeEach
    void initCollector() {
        ReportCollector.init("test");
    }

    @ParameterizedTest(name = "version \"{0}\" -> \"{1}\"")
    @CsvSource({
        "1.0,        1.0.0",
        "1,          1.0.0",
        "2.3,        2.3.0",
        "1.2.3,      1.2.3",
        "1.2.3-rc.1, 1.2.3-rc.1",
        "1.2.3+b5,   1.2.3+b5",
        "v1,         0.0.1",
        "latest,     0.0.1",
        "1.0.0.0,    0.0.1",
    })
    void versionIsNormalisedToSemver(String in, String expected) {
        assertEquals(expected, SpecConvert.normaliseVersion(in));
    }

    @Test
    void missingVersionDefaultsAndStaysQuiet() {
        assertEquals("0.0.1", SpecConvert.normaliseVersion(null));
        assertTrue(ReportCollector.get().getReport().issues.isEmpty());
    }

    @Test
    void nonSemverVersionIsReported() {
        SpecConvert.normaliseVersion("latest");
        assertEquals(1, ReportCollector.get().getReport().summary.statistics.warningsCount);
    }

    @Test
    void paddedVersionIsInformationalOnly() {
        SpecConvert.normaliseVersion("1.0");
        assertEquals(0, ReportCollector.get().getReport().summary.statistics.warningsCount);
        assertEquals(1, ReportCollector.get().getReport().issues.size());
    }

    @Test
    void endOnDataConditionAndDefaultBecomesEndNotTodo(@TempDir Path dir) throws IOException {
        Path in = dir.resolve("end-switch.yaml");
        Files.writeString(in, """
                id: endswitch
                version: '1.0'
                specVersion: '0.8'
                name: End switch
                start: Check
                states:
                - name: Check
                  type: switch
                  dataConditions:
                  - name: Done
                    condition: "${ .done }"
                    end: true
                  - name: More
                    condition: "${ .more }"
                    transition: Check
                  defaultCondition:
                    end: true
                """);

        ExampleMigrator.Result r = ExampleMigrator.migrate(in, "default");

        assertFalse(r.yaml().contains("TODO"), r.yaml());
        JsonNode cases = r.tree().path("do").get(0).path("Check").path("switch");
        assertEquals("end", cases.get(0).path("done").path("then").asText());
        assertEquals("Check", cases.get(1).path("more").path("then").asText());
        assertEquals("end", cases.get(2).path("default").path("then").asText());
        assertEquals(0, r.validationErrors());
        assertEquals("1.0.0", r.tree().path("document").path("version").asText());
    }
}
