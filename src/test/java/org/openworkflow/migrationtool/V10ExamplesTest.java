package org.openworkflow.migrationtool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.DynamicContainer.dynamicContainer;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.openworkflow.migrationtool.validator.OutputValidator;
import org.openworkflow.migrationtool.validator.ValidationResult;

/**
 * Treats the spec repository's {@code main} branch examples as known-good 1.0 documents and checks
 * that the tool's own consumers of 1.0 (the SDK reader and {@link OutputValidator}) accept them.
 *
 * <p>These are not migration inputs; they guard against the tool's 1.0 expectations drifting away
 * from the published spec. Failures that are understood are registered in {@link KnownIssues}.
 *
 * <p>Two things are intentionally NOT asserted: {@code document.dsl} (the examples declare
 * {@code 1.1.0}, while the tool emits {@code 1.0.0}) and {@code unknown_task_type} findings, since
 * the validator documents that task types the migration never produces ({@code emit}, {@code raise},
 * {@code run}, {@code try}, ...) are out of scope.
 */
@Tag("examples")
class V10ExamplesTest {

    private static final YAMLMapper YAML = new YAMLMapper();

    @TestFactory
    Stream<DynamicNode> specExamples() {
        return ExampleFixtures.v10().map(this::containerFor);
    }

    private DynamicNode containerFor(Path file) {
        String name = file.getFileName().toString();
        return dynamicContainer(name, List.of(
                dynamicTest("is parseable YAML with document + do", () -> {
                    JsonNode n = YAML.readTree(file.toFile());
                    assertEquals(true, n.has("document"), "document");
                    assertEquals(true, n.path("do").isArray(), "do is an array");
                }),
                knownDynamic(name, KnownIssues.SDK_READS_V10,
                        () -> ExampleMigrator.readAs10WithSchemaValidation(file)),
                knownDynamic(name, KnownIssues.VALIDATOR_ACCEPTS_V10, () -> {
                    JsonNode n = YAML.readTree(file.toFile());
                    // dsl is deliberately not asserted (see class javadoc)
                    List<String> findings = new OutputValidator().validate(n).stream()
                            .filter(v -> !v.path.equals("document.dsl"))
                            .filter(v -> !v.rule.equals("unknown_task_type"))
                            .filter(v -> v.severity == ValidationResult.Severity.ERROR)
                            .map(v -> v.path + " " + v.rule)
                            .toList();
                    assertEquals(List.of(), findings, "OutputValidator errors");
                })));
    }

    private static DynamicTest knownDynamic(
            String file, String check, Checks.Check body) {
        String reason = KnownIssues.reason10(check, file);
        return dynamicTest(reason == null ? check : check + "  [KNOWN ISSUE]",
                () -> Checks.run(check, file, reason, body));
    }
}
