package org.openworkflow.migrationtool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.api.WorkflowWriter;
import io.serverlessworkflow.api.types.DurationInline;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.openworkflow.migrationtool.report.MigrationReport;
import org.openworkflow.migrationtool.report.ReportCollector;
import org.openworkflow.migrationtool.validator.OutputValidator;
import org.openworkflow.migrationtool.validator.ValidationResult;

/**
 * Runs the migration pipeline in-process (read -> convert -> serialise -> validate) for a single
 * input file, mirroring what {@code SpecConvert.run} does but without touching the file system for
 * output or calling {@code System.exit}.
 */
final class ExampleMigrator {

    /** Everything a test may want to assert on for one migrated example. */
    record Result(
            int sourceStateCount,
            String yaml,
            JsonNode tree,
            List<ValidationResult> validation,
            MigrationReport report) {

        long validationErrors() {
            return validation.stream()
                    .filter(v -> v.severity == ValidationResult.Severity.ERROR)
                    .count();
        }

        long reportErrors() {
            return report.summary.statistics.errorsCount;
        }
    }

    private static final ObjectMapper YAML = new YAMLMapper();

    private ExampleMigrator() {}

    static Result migrate(Path input, String namespace) throws IOException {
        ReportCollector.init(input.getFileName().toString());

        io.serverlessworkflow.api.Workflow wf08 = SpecConvert.read(input);
        io.serverlessworkflow.api.types.Workflow wf10 = SpecConvert.convert(wf08, namespace);

        WorkflowFormat format = WorkflowFormat.YAML;
        format.mapper().addMixIn(DurationInline.class, DurationInlineMixIn.class);
        String yaml = WorkflowWriter.workflowAsString(wf10, format);

        JsonNode tree = YAML.readTree(yaml);
        List<ValidationResult> validation = new OutputValidator().validate(tree);
        int sourceStates = wf08.getStates() != null ? wf08.getStates().size() : 0;
        return new Result(sourceStates, yaml, tree, validation, ReportCollector.get().getReport());
    }

    /** Parses a document with the 1.0 SDK including JSON-schema validation. Throws if invalid. */
    static io.serverlessworkflow.api.types.Workflow readAs10WithSchemaValidation(String yaml)
            throws IOException {
        return WorkflowReader.readWorkflowFromString(yaml, WorkflowFormat.YAML);
    }

    static io.serverlessworkflow.api.types.Workflow readAs10WithSchemaValidation(Path path)
            throws IOException {
        return WorkflowReader.readWorkflow(path, WorkflowFormat.YAML, WorkflowReader.validation());
    }
}
