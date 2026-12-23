package org.openworkflow.migrationtool;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.openworkflow.migrationtool.report.MigrationReport;
import org.openworkflow.migrationtool.report.ReportCollector;
import org.openworkflow.migrationtool.report.ReportWriter;
import org.openworkflow.migrationtool.validator.OutputValidator;
import org.openworkflow.migrationtool.validator.ValidationResult;
import org.openworkflow.migrationtool.transformer.Callback;
import org.openworkflow.migrationtool.transformer.DataFilters;
import org.openworkflow.migrationtool.transformer.Event;
import org.openworkflow.migrationtool.transformer.FunctionDefs;
import org.openworkflow.migrationtool.transformer.ForEach;
import org.openworkflow.migrationtool.transformer.Inject;
import org.openworkflow.migrationtool.transformer.Operation;
import org.openworkflow.migrationtool.transformer.Parallel;
import org.openworkflow.migrationtool.transformer.Sleep;
import org.openworkflow.migrationtool.transformer.Switch;
import org.openworkflow.migrationtool.transformer.util;
import org.openworkflow.migrationtool.report.MigrationReport.Category;
import org.openworkflow.migrationtool.report.MigrationReport.Severity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

// 0.8
import io.serverlessworkflow.api.mapper.JsonObjectMapper;
import io.serverlessworkflow.api.mapper.YamlObjectMapper;
import io.serverlessworkflow.api.states.CallbackState;
import io.serverlessworkflow.api.states.EventState;
import io.serverlessworkflow.api.states.ForEachState;
import io.serverlessworkflow.api.states.InjectState;
import io.serverlessworkflow.api.states.ParallelState;
import io.serverlessworkflow.api.states.OperationState;
import io.serverlessworkflow.api.states.SleepState;
import io.serverlessworkflow.api.states.SwitchState;
import io.serverlessworkflow.api.interfaces.State;

// 1.0
import io.serverlessworkflow.api.types.Document;
import io.serverlessworkflow.api.types.DurationInline;
import io.serverlessworkflow.api.types.TaskItem;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowWriter;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.util.Map;

// Workflow10 = io.serverlessworkflow.api.types.Workflow  (1.0 output)
// Workflow08 = io.serverlessworkflow.api.Workflow        (0.8 input, referenced by FQN)

/** MixIn that suppresses zero-valued fields on DurationInline during serialisation. */
@JsonInclude(JsonInclude.Include.NON_DEFAULT)
interface DurationInlineMixIn {}

/**
 * SpecConvert — CNCF Serverless Workflow spec 0.8 -> 1.0 converter.
 *
 * Input  is parsed via the 0.8 SDK (serverlessworkflow-api 4.1.0.Final).
 * Output is built via the 1.0 SDK (serverlessworkflow-types 7.25.0.Final).
 *
 * Usage:
 *   ows-migrate <input-file> [-o <output-file>] [-f yaml|json] [-n <namespace>] [--strict true|false] [--report-format json|markdown]
 *
 * Output defaults to <input-stem>-migrated.yaml if -o is not given.
 * Both JSON (.json) and YAML (.yaml / .yml) input files are supported.
 */
public class SpecConvert {

    private static final Logger log = LoggerFactory.getLogger(SpecConvert.class);

    public static void main(String[] args) {
        if (args.length == 0 || "-h".equals(args[0]) || "--help".equals(args[0])) {
            util.printUsage();
            return;
        }

        try {
            run(args);
        } catch (IllegalArgumentException e) {
            log.error("Error: {}", e.getMessage());
            log.error("Run with --help for usage information.");
            System.exit(2);
        } catch (java.nio.file.NoSuchFileException e) {
            log.error("Error: Input file not found: {}", e.getFile());
            System.exit(2);
        } catch (IOException e) {
            log.error("Error: {}", e.getMessage());
            log.debug("I/O error detail", e);
            System.exit(1);
        } catch (Exception e) {
            log.error("Unexpected error: {}", e.getMessage());
            log.debug("Unexpected error detail", e);
            System.exit(1);
        }
    }

    /**
     * Core logic extracted from main() so that exceptions can propagate to a single
     * top-level handler that formats them as user-friendly CLI messages.
     */
    private static void run(String[] args) throws IOException {
        // Parse arguments: ows-migrate <input> [-o <output>]
        Path inputPath = null;
        Path outputPath = null;
        Path reportPath = null;
        String outFormat = "yaml";
        boolean outFormatExplicit = false;
        String namespace = "default";
        boolean strict = false;
        String reportFormat = "json";

        // Track which flags have already been seen so duplicate uses can be reported.
        java.util.Set<String> seen = new java.util.HashSet<>();

        for (int i = 0; i < args.length; i++) {
            if ("-o".equals(args[i]) || "--output".equals(args[i])) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException(args[i] + " requires a file path argument.");
                }
                if (!seen.add("-o")) {
                    log.warn("Warning: -o / --output specified more than once; using the last value.");
                }
                outputPath = Path.of(args[++i]);
            } else if ("-f".equals(args[i]) || "--format".equals(args[i])) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("-f requires a format argument.");
                } else if (!(args[i+1].equals("yaml") || args[i+1].equals("json"))){
                    throw new IllegalArgumentException(args[i] + " requires either 'json' or 'yaml' as format.");
                }
                if (!seen.add("-f")) {
                    log.warn("Warning: -f / --format specified more than once; using the last value.");
                }
                outFormat = (args[++i]);
                outFormatExplicit = true;
            } else if ("-n".equals(args[i]) || "--namespace".equals(args[i])) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException(args[i] + " requires a namespace argument.");
                }
                if (!seen.add("-n")) {
                    log.warn("Warning: -n / --namespace specified more than once; using the last value.");
                }
                namespace = (args[++i]);
            } else if ("-r".equals(args[i]) || "--report".equals(args[i])) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException(args[i] + " requires a file path argument.");
                }
                if (!seen.add("-r")) {
                    log.warn("Warning: -r / --report specified more than once; using the last value.");
                }
                reportPath = Path.of(args[++i]);
            } else if ("--report-format".equals(args[i])) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("--report-format requires 'json' or 'markdown' as an argument.");
                }
                String val = args[++i];
                if ("json".equals(val)) {
                    reportFormat = val;
                } else if ("markdown".equals(val) || "md".equals(val)) {
                    reportFormat = "markdown";
                } else {
                    throw new IllegalArgumentException("--report-format requires 'json', 'md', or 'markdown', got: '" + val + "'.");
                }
                if (!seen.add("--report-format")) {
                    log.warn("Warning: --report-format specified more than once; using the last value.");
                }
            } else if ("--strict".equals(args[i])) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("--strict requires 'true' or 'false' as an argument.");
                }
                String val = args[++i];
                if ("true".equals(val)) {
                    strict = true;
                } else if ("false".equals(val)) {
                    strict = false;
                } else {
                    throw new IllegalArgumentException("--strict requires 'true' or 'false', got: '" + val + "'.");
                }
                if (!seen.add("--strict")) {
                    log.warn("Warning: --strict specified more than once; using the last value.");
                }
            } else if (inputPath == null) {
                inputPath = Path.of(args[i]);
            } else {
                throw new IllegalArgumentException("Unexpected argument: " + args[i]);
            }
        }

        if (inputPath == null) {
            throw new IllegalArgumentException("No input file specified.");
        }

        if (!inputPath.toFile().exists()) {
            throw new IllegalArgumentException("Input file does not exist: " + inputPath);
        }

        if (!inputPath.toFile().isFile()) {
            throw new IllegalArgumentException("Input path is not a file: " + inputPath);
        }

        // If -o was given without -f, infer the format from the output file extension.
        // If both were given explicitly and they conflict, warn.
        if (outputPath != null) {
            String outputFileName = outputPath.getFileName().toString().toLowerCase();
            boolean isJsonExt = outputFileName.endsWith(".json");
            boolean isYamlExt = outputFileName.endsWith(".yaml") || outputFileName.endsWith(".yml");

            if (outFormatExplicit) {
                // Both -o and -f supplied — use -o format
                boolean matches = "json".equals(outFormat) ? isJsonExt : isYamlExt;
                if (!matches) {
                    String inferredFormat = isYamlExt ? "yaml" : "json";
                    log.warn(
                            "Output path '" + outputPath.getFileName() + "' does not match -f '" + outFormat + "'. "
                            + "Using extension format: " + inferredFormat + ".");
                    outFormat = inferredFormat;
                }
            } else if (isJsonExt) {
                // -o given alone with a .json extension — infer json format
                outFormat = "json";
            }
            // .yaml/.yml with no -f keeps the default "yaml"; any other extension also keeps "yaml"
        }

        // Validate that an explicit --report path extension matches --report-format
        if (reportPath != null) {
            String reportFileName = reportPath.getFileName().toString().toLowerCase();
            boolean isMarkdownExt = reportFileName.endsWith(".md") || reportFileName.endsWith(".markdown");
            boolean isJsonExt = reportFileName.endsWith(".json");
            boolean extensionMatchesFormat = "markdown".equals(reportFormat) ? isMarkdownExt : isJsonExt;
            if (!extensionMatchesFormat) {
                String inferredFormat = isMarkdownExt ? "markdown" : "json";
                log.warn(
                        "Report path '" + reportPath.getFileName() + "' does not match --report-format '" + reportFormat + "'. "
                        + "Using extension format: " + inferredFormat + ".");
                reportFormat = inferredFormat;
            }
        }

        // Default output: <stem>-migrated.yaml alongside the input file
        if (outputPath == null) {
            String inputName = inputPath.getFileName().toString();
            String stem = inputName.contains(".")
                    ? inputName.substring(0, inputName.lastIndexOf('.'))
                    : inputName;
            Path parent = inputPath.getParent();
            outputPath = (parent != null ? parent : Path.of(".")).resolve(stem + "-migrated." + outFormat);
        }

        // Initialise report collector for this run
        ReportCollector.init(inputPath.getFileName().toString());

        io.serverlessworkflow.api.Workflow wf08 = read(inputPath);
        int totalStates = wf08.getStates() != null ? wf08.getStates().size() : 0;

        io.serverlessworkflow.api.types.Workflow wf10 = convert(wf08, namespace);
        WorkflowFormat format = "json".equals(outFormat) ? WorkflowFormat.JSON : WorkflowFormat.YAML;

        // Suppress zero-valued duration fields (days:0, hours:0, etc.) from the output
        format.mapper().addMixIn(DurationInline.class, DurationInlineMixIn.class);

        WorkflowWriter.writeWorkflow(outputPath, wf10, format);
        log.info("Wrote converted file to: {}", outputPath);

        // ----------------------------------------------------------------
        // Validate the serialised 1.0 output
        // ----------------------------------------------------------------
        ObjectMapper validationMapper = "yaml".equals(outFormat)
                ? new YAMLMapper()
                : new ObjectMapper();
        JsonNode outputTree = validationMapper.readTree(outputPath.toFile());
        List<ValidationResult> validationResults = new OutputValidator().validate(outputTree);
        for (ValidationResult vr : validationResults) {
            log.warn("validation: {} — {}: {}", vr.path, vr.rule, vr.message);
            MigrationReport.Severity severity = vr.severity == ValidationResult.Severity.ERROR
                    ? MigrationReport.Severity.ERROR
                    : MigrationReport.Severity.WARNING;
            ReportCollector.get().addIssue(
                    severity,
                    MigrationReport.Category.validation,
                    vr.path,
                    vr.message,
                    null, null,
                    vr.rule);
        }
        if (validationResults.isEmpty()) {
            log.info("Output validation passed with no findings.");
        }

        // Finalise and write the migration report
        int migratedStates = wf10.getDo() != null ? wf10.getDo().size() : 0;
        boolean failed = ReportCollector.get().finalise(totalStates, migratedStates, strict);
        MigrationReport report = ReportCollector.get().getReport();

        String inputName = inputPath.getFileName().toString();
        String stem = inputName.contains(".")
                ? inputName.substring(0, inputName.lastIndexOf('.'))
                : inputName;
        if (reportPath == null) {
            String reportExtension = "markdown".equals(reportFormat) ? "md" : "json";
            reportPath = (outputPath.getParent() != null
                    ? outputPath.getParent() : Path.of(".")).resolve(stem + "-report." + reportExtension);
        }
        ReportWriter.forFormat(reportFormat).write(report, reportPath);
        log.info("Wrote migration report to: {}", reportPath);

        if (failed) {
            log.error("Strict mode is enabled and warnings were produced — exiting with failure.");
            System.exit(1);
        }
    }

    /**
     * Parse a JSON or YAML file into a 0.8 workflow instance.
     */
    public static io.serverlessworkflow.api.Workflow read(Path path) throws IOException {
        ObjectMapper mapper = util.isYaml(path) ? new YamlObjectMapper() : new JsonObjectMapper();
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        io.serverlessworkflow.api.Workflow wf = mapper.readValue(path.toFile(), io.serverlessworkflow.api.Workflow.class);
        JsonNode raw = mapper.readTree(path.toFile());
        restoreExternalFunctionsReference(raw, wf, path);
        restoreExternalEventsReference(raw, wf, path);
        return wf;
    }

    /**
     * When {@code functions} is a string (an external file/URI), the 0.8 SDK tries to load it from
     * the classpath, fails, and keeps neither the string nor any definitions. Put the reference
     * back and, if the file sits next to the workflow, load its definitions; otherwise the
     * migration reports the unreadable reference instead of silently dropping the functions.
     */
    private static void restoreExternalFunctionsReference(JsonNode raw, io.serverlessworkflow.api.Workflow wf,
            Path workflowPath) {
        JsonNode functions = raw.get("functions");
        if (functions == null || !functions.isTextual()) {
            return;
        }
        if (wf.getFunctions() == null) {
            wf.setFunctions(new io.serverlessworkflow.api.workflow.Functions());
        }
        wf.getFunctions().setRefValue(functions.asText());
        JsonNode defs = loadExternalDefinitions(functions.asText(), "functions", workflowPath);
        if (defs != null) {
            try {
                io.serverlessworkflow.api.functions.FunctionDefinition[] parsed = new JsonObjectMapper()
                        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                        .treeToValue(defs, io.serverlessworkflow.api.functions.FunctionDefinition[].class);
                wf.getFunctions().setFunctionDefs(new ArrayList<>(List.of(parsed)));
                wf.getFunctions().setRefValue(null);
            } catch (IOException | RuntimeException e) {
                log.warn("Could not parse external functions file '{}': {}", functions.asText(), e.getMessage());
            }
        }
    }

    /** Same as {@link #restoreExternalFunctionsReference} for the {@code events} definitions. */
    private static void restoreExternalEventsReference(JsonNode raw, io.serverlessworkflow.api.Workflow wf,
            Path workflowPath) {
        JsonNode events = raw.get("events");
        if (events == null || !events.isTextual()) {
            return;
        }
        if (wf.getEvents() == null) {
            wf.setEvents(new io.serverlessworkflow.api.workflow.Events());
        }
        wf.getEvents().setRefValue(events.asText());
        JsonNode defs = loadExternalDefinitions(events.asText(), "events", workflowPath);
        if (defs != null) {
            try {
                io.serverlessworkflow.api.events.EventDefinition[] parsed = new JsonObjectMapper()
                        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                        .treeToValue(defs, io.serverlessworkflow.api.events.EventDefinition[].class);
                wf.getEvents().setEventDefs(new ArrayList<>(List.of(parsed)));
                wf.getEvents().setRefValue(null);
            } catch (IOException | RuntimeException e) {
                log.warn("Could not parse external events file '{}': {}", events.asText(), e.getMessage());
            }
        }
    }

    /**
     * Load the {@code key} array from an external definitions file that sits relative to the
     * workflow ({@code file://} prefix allowed). Remote (http/https) references are never fetched.
     *
     * @return the array node, or {@code null} if the file is absent, remote or not in the expected shape
     */
    private static JsonNode loadExternalDefinitions(String reference, String key, Path workflowPath) {
        if (reference.startsWith("http://") || reference.startsWith("https://")) {
            return null;
        }
        String relative = reference.startsWith("file://") ? reference.substring("file://".length()) : reference;
        Path dir = workflowPath.toAbsolutePath().getParent();
        Path file = dir == null ? Path.of(relative) : dir.resolve(relative).normalize();
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            ObjectMapper mapper = util.isYaml(file) ? new YamlObjectMapper() : new JsonObjectMapper();
            JsonNode root = mapper.readTree(file.toFile());
            JsonNode defs = root.isArray() ? root : root.get(key);
            if (defs != null && defs.isArray()) {
                log.info("Loaded external {} definitions from {}", key, file);
                return defs;
            }
            log.warn("External file '{}' has no '{}' array; ignoring it.", file, key);
        } catch (IOException e) {
            log.warn("Could not read external {} file '{}': {}", key, file, e.getMessage());
        }
        return null;
    }

    /**
     * Convert a parsed 0.8 workflow into 1.0.
     */
    public static io.serverlessworkflow.api.types.Workflow convert(
            io.serverlessworkflow.api.Workflow src, String namespace) {

        Document document = buildDocument(src, namespace);
        List<TaskItem> doList = buildDo(src, namespace);
        io.serverlessworkflow.api.types.Workflow wf10 =
                new io.serverlessworkflow.api.types.Workflow(document, doList);
        wf10.setUse(FunctionDefs.build(src));
        return wf10;
    }

    // ---------------------------------------------------------------
    // 1.0 document builder
    // ---------------------------------------------------------------

    /**
     * Build the top-level document block from 0.8 fields
     */
    private static Document buildDocument(io.serverlessworkflow.api.Workflow src, String namespace) {
        // dsl — always "1.0.0" for output
        String dsl = "1.0.0";
        log.info("dsl set to {}", dsl);

        // namespace — 0.8 spec has no namespace field; fall back to "default"
        log.info("namespace set to {}", namespace);

        // name — mapped from 0.8 "id"
        String name = src.getId() != null ? src.getId() : "unnamed";
        log.info("name set to {}", name);

        // version — carried over, normalised to the semver the 1.0 schema requires
        String version = normaliseVersion(src.getVersion());
        log.info("version set to {}", version);

        Document document = new Document(dsl, namespace, name, version);

        // title — mapped from 0.8 "name"
        if (src.getName() != null) {
            document.withTitle(src.getName());
        }

        // summary — mapped from 0.8 "description"
        if (src.getDescription() != null) {
            document.withSummary(src.getDescription());
        }

        return document;
    }

    private static final java.util.regex.Pattern SEMVER = java.util.regex.Pattern.compile(
            "^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?$");
    private static final java.util.regex.Pattern PARTIAL_VERSION =
            java.util.regex.Pattern.compile("^(0|[1-9]\\d*)(\\.(0|[1-9]\\d*))?$");

    /**
     * 0.8 allows free-form versions such as "1.0"; the 1.0 schema requires semver.
     * "1" and "1.0" are padded to "1.0.0"; anything else that is not semver is replaced with
     * "0.0.1" and reported, since it cannot be mapped faithfully.
     */
    public static String normaliseVersion(String version) {
        if (version == null) {
            return "0.0.1";
        }
        String v = version.trim();
        if (SEMVER.matcher(v).matches()) {
            return v;
        }
        if (PARTIAL_VERSION.matcher(v).matches()) {
            String padded = v.contains(".") ? v + ".0" : v + ".0.0";
            ReportCollector.get().addIssue(Severity.INFO, Category.state_transformation,
                    "version", "Version '" + v + "' is not semver; padded to '" + padded + "'.",
                    v, padded, null);
            return padded;
        }
        ReportCollector.get().addIssue(Severity.WARNING, Category.state_transformation,
                "version", "Version '" + v + "' cannot be expressed as semver; replaced with '0.0.1'.",
                v, "0.0.1", "Set document.version to the intended semantic version.");
        return "0.0.1";
    }

    // -----------------------------------------------------------------------
    // 1.0 do-list builder
    // -----------------------------------------------------------------------

    /** Data filters are not migrated; report each one that would change the workflow's data. */
    private static void reportDataFilters(String stateName, State state) {
        if (state instanceof io.serverlessworkflow.api.states.DefaultState ds) {
            boolean migrated = state instanceof OperationState os ? Operation.migratesStateFilter(os)
                    : state instanceof EventState || state instanceof CallbackState;
            DataFilters.reportState(stateName, ds.getStateDataFilter(), migrated);
        }
        String where = "states[" + stateName + "]";
        if (state instanceof EventState es && es.getOnEvents() != null) {
            es.getOnEvents().forEach(oe -> DataFilters.reportEvent(where, oe.getEventDataFilter(), true));
        } else if (state instanceof CallbackState cs) {
            DataFilters.reportEvent(where, cs.getEventDataFilter(), true);
        } else if (state instanceof SwitchState ss && ss.getEventConditions() != null) {
            ss.getEventConditions().forEach(c -> DataFilters.reportEvent(where, c.getEventDataFilter(), false));
        }
    }

    /**
     * Build the 1.0 do block from the 0.8 states list.
     * Each state becomes a TaskItem keyed by the state's name.
     *
     * Handled mappings:
     *   inject    - set             (state data → set variables)
     *   sleep     - wait            (ISO 8601 duration → DurationInline)
     *   switch    - switch          (dataConditions + defaultCondition)
     *   parallel  - fork            (branches + completionType)
     *   event     - listen          (onEvents + exclusive flag)
     *   operation - call            (actions → call tasks; sequential = do, parallel = fork)
     *   forEach   - for             (inputCollection + iterationParam + actions)
     *   callback  - do[call+listen+switch]  (action → listen → conditional route)
     */
    private static List<TaskItem> buildDo(io.serverlessworkflow.api.Workflow src, String namespace) {
        List<TaskItem> items = new ArrayList<>();

        if (src.getStates() == null) {
            return items;
        }

        // Build a name→type lookup from the workflow's top-level event definitions
        Map<String, String> eventTypeByName = util.buildEventTypeMap(src);

        for (State state : src.getStates()) {
            String stateName = state.getName() != null ? state.getName() : "unnamed";

            reportDataFilters(stateName, state);
            try {
            if (state instanceof InjectState) {
                items.add(Inject.handleInject(stateName, (InjectState) state));

            } else if (state instanceof SleepState) {
                items.add(Sleep.handleSleep(stateName, (SleepState) state));

            } else if (state instanceof SwitchState) {
                items.add(Switch.handleSwitch(stateName, (SwitchState) state, eventTypeByName));

            } else if (state instanceof ParallelState) {
                items.add(Parallel.handleParallel(stateName, (ParallelState) state, namespace, eventTypeByName));

            } else if (state instanceof OperationState) {
                items.add(Operation.handleOperation(stateName, (OperationState) state, namespace, eventTypeByName));

            } else if (state instanceof EventState) {
                items.add(Event.handleEvent(stateName, (EventState) state, eventTypeByName, namespace));

            } else if (state instanceof ForEachState) {
                items.add(ForEach.handleForEach(stateName, (ForEachState) state, namespace, eventTypeByName));

            } else if (state instanceof CallbackState) {
                items.add(Callback.handleCallback(stateName, (CallbackState) state, eventTypeByName, namespace));

            } else {
                log.warn("Unsupported state type for state '{}' ({}); skipping.",
                        stateName, state.getClass().getSimpleName());
                ReportCollector.get().addIssue(
                        Severity.ERROR,
                        Category.unsupported_feature,
                        "states[" + stateName + "]",
                        "State type " + state.getClass().getSimpleName() + " has no 1.0 equivalent; state was skipped.",
                        null, null, "Manually implement this state in the converted workflow.");
            }
            } catch (IllegalArgumentException e) {
                log.error("Error converting state '{}': {}; skipping.", stateName, e.getMessage());
                ReportCollector.get().addIssue(
                        Severity.ERROR,
                        Category.unsupported_feature,
                        "states[" + stateName + "]",
                        "State could not be converted: " + e.getMessage(),
                        null, null, "Fix the source workflow and re-run the migration.");
            }
        }

        return items;
    }
  
}
