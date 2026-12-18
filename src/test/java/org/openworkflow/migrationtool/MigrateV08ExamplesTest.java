package org.openworkflow.migrationtool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicContainer.dynamicContainer;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

/**
 * Migrates every 0.8.x example from the spec's 0.8.x examples README and checks the 1.0 result.
 *
 * <p>Each example becomes a container with one test per check. Checks that currently fail because
 * of a known defect are listed in {@link KnownIssues} and are asserted to still fail, so the suite
 * is green today and turns red the moment a fix lands without the registry being updated.
 *
 * <p>Fixtures are refreshed with {@code python3 scripts/fetch-examples.py}.
 */
@Tag("examples")
class MigrateV08ExamplesTest {

    private static final Pattern SEMVER = Pattern.compile(
            "^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?$");
    private static final Set<String> FLOW_KEYWORDS = Set.of("continue", "end", "exit");

    @TestFactory
    Stream<DynamicNode> migrate() {
        return ExampleFixtures.v08().map(this::containerFor);
    }

    private DynamicNode containerFor(Path input) {
        String file = input.getFileName().toString();
        ExampleMigrator.Result result;
        try {
            result = ExampleMigrator.migrate(input, "default");
        } catch (Exception e) {
            // A crash is never an expected outcome: surface it as a single failing test.
            return dynamicContainer(file, List.of(dynamicTest("migrates without throwing", () -> {
                throw e;
            })));
        }
        final ExampleMigrator.Result r = result;

        List<DynamicTest> tests = new ArrayList<>();
        tests.add(hard("document header is mapped from 0.8", () -> assertHeader(input, r)));
        tests.add(hard("output passes 1.0 schema (version normalised)", () -> assertSchema(r)));
        tests.add(hard("every data filter is migrated or reported", () -> assertDataFiltersAccountedFor(input, r)));
        tests.add(known(file, KnownIssues.SEMVER, () -> assertSemver(r)));
        tests.add(known(file, KnownIssues.TOOL_VALIDATOR, () -> assertToolValidator(r)));
        tests.add(known(file, KnownIssues.NO_PLACEHOLDERS, () -> assertNoPlaceholders(r)));
        tests.add(known(file, KnownIssues.STATE_COUNT, () -> assertStateCount(r)));
        tests.add(known(file, KnownIssues.TRANSITIONS, () -> assertTransitionsResolve(r)));
        tests.add(known(file, KnownIssues.NO_REPORT_ERRORS, () -> assertNoReportErrors(r)));
        return dynamicContainer(file, tests);
    }

    // ---------------------------------------------------------------------------------------
    // Test construction helpers
    // ---------------------------------------------------------------------------------------

    private interface Body extends Checks.Check {}

    private static DynamicTest hard(String name, Body body) {
        return dynamicTest(name, body::run);
    }

    private static DynamicTest known(String file, String check, Body body) {
        String reason = KnownIssues.reason08(check, file);
        String display = reason == null ? check : check + "  [KNOWN ISSUE]";
        return dynamicTest(display, () -> Checks.run(check, file, reason, body));
    }

    // ---------------------------------------------------------------------------------------
    // Checks
    // ---------------------------------------------------------------------------------------

    private static void assertHeader(Path input, ExampleMigrator.Result r) throws IOException {
        io.serverlessworkflow.api.Workflow src = SpecConvert.read(input);
        JsonNode doc = r.tree().get("document");
        assertEquals("1.0.0", doc.path("dsl").asText(), "document.dsl");
        assertEquals("default", doc.path("namespace").asText(), "document.namespace");
        assertEquals(src.getId(), doc.path("name").asText(), "document.name <- 0.8 id");
        if (src.getName() != null) {
            assertEquals(src.getName(), doc.path("title").asText(), "document.title <- 0.8 name");
        }
        if (src.getDescription() != null) {
            assertEquals(src.getDescription(), doc.path("summary").asText(), "document.summary");
        }
    }

    /**
     * Validates against the official 1.0 JSON schema via the SDK. The version string is replaced
     * first so this check isolates structural problems from the (separately tracked) semver
     * defect.
     */
    /**
     * Data filters change the data a workflow sees, so one that is neither migrated nor reported
     * would give a workflow that runs but behaves differently. Filters are not migrated yet, so
     * each non-empty one in the source must appear in the report.
     */
    private static void assertDataFiltersAccountedFor(Path input, ExampleMigrator.Result r) throws IOException {
        int inSource = countFilters(new com.fasterxml.jackson.databind.ObjectMapper(
                input.toString().endsWith(".json") ? null : new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                .readTree(input.toFile()));
        long reported = r.report().issues.stream()
                .filter(i -> i.sourceLocation != null && i.sourceLocation.contains("DataFilter")).count();
        assertEquals(inSource, reported, "data filters in the source vs. reported");
    }

    private static int countFilters(JsonNode n) {
        int count = 0;
        for (var it = n.fields(); it.hasNext(); ) {
            var e = it.next();
            if (e.getKey().endsWith("DataFilter") && e.getValue().isObject() && e.getValue().size() > 0) {
                count++;
            }
            count += countFilters(e.getValue());
        }
        for (JsonNode child : n) {
            if (n.isArray()) {
                count += countFilters(child);
            }
        }
        return count;
    }

    private static void assertSchema(ExampleMigrator.Result r) throws IOException {
        String normalised = r.yaml().replaceAll("(?m)^  version: .*$", "  version: 1.0.0");
        ExampleMigrator.readAs10WithSchemaValidation(normalised);
    }

    private static void assertSemver(ExampleMigrator.Result r) {
        JsonNode version = r.tree().path("document").path("version");
        assertTrue(version.isTextual() && SEMVER.matcher(version.asText()).matches(),
                "document.version must be a semver string but was: " + version);
    }

    private static void assertToolValidator(ExampleMigrator.Result r) {
        assertEquals(0, r.validationErrors(), () -> "OutputValidator errors: " + r.validation().stream()
                .map(v -> v.path + " " + v.rule)
                .toList());
    }

    private static void assertNoPlaceholders(ExampleMigrator.Result r) {
        List<String> found = new ArrayList<>();
        collectPlaceholders(r.tree(), "", found);
        assertTrue(found.isEmpty(), () -> "placeholders left in output: " + found);
    }

    private static void collectPlaceholders(JsonNode n, String path, List<String> out) {
        if (n.isObject()) {
            for (var e : n.properties()) {
                if (e.getKey().equals("_warning")) out.add(path + "._warning");
                collectPlaceholders(e.getValue(), path + "." + e.getKey(), out);
            }
        } else if (n.isArray()) {
            for (int i = 0; i < n.size(); i++) collectPlaceholders(n.get(i), path + "[" + i + "]", out);
        } else if (n.isTextual() && n.asText().equals("TODO")) {
            out.add(path + "=TODO");
        }
    }

    private static void assertStateCount(ExampleMigrator.Result r) {
        assertEquals(r.sourceStateCount(), r.tree().path("do").size(),
                "number of top-level tasks must equal number of 0.8 states");
    }

    private static void assertTransitionsResolve(ExampleMigrator.Result r) {
        List<String> names = new ArrayList<>();
        collectTaskNames(r.tree().path("do"), names);
        List<String> targets = new ArrayList<>();
        collectThen(r.tree().path("do"), targets);
        List<String> dangling = targets.stream()
                .filter(t -> !FLOW_KEYWORDS.contains(t) && !names.contains(t))
                .distinct()
                .toList();
        assertTrue(dangling.isEmpty(), () -> "`then` targets with no matching task: " + dangling);
    }

    private static void collectTaskNames(JsonNode doList, List<String> out) {
        if (!doList.isArray()) return;
        for (JsonNode item : doList) {
            for (var e : item.properties()) {
                out.add(e.getKey());
                collectTaskNames(e.getValue().path("do"), out);
            }
        }
    }

    private static void collectThen(JsonNode n, List<String> out) {
        if (n.isObject()) {
            for (var e : n.properties()) {
                if (e.getKey().equals("then") && e.getValue().isTextual()) out.add(e.getValue().asText());
                collectThen(e.getValue(), out);
            }
        } else if (n.isArray()) {
            n.forEach(c -> collectThen(c, out));
        }
    }

    private static void assertNoReportErrors(ExampleMigrator.Result r) {
        assertEquals(0, r.reportErrors(), () -> "report errors: " + r.report().issues.stream()
                .filter(i -> "ERROR".equals(i.severity))
                .map(i -> i.sourceLocation + ": " + i.message)
                .toList());
    }
}
