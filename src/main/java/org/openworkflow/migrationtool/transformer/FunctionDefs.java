package org.openworkflow.migrationtool.transformer;

import io.serverlessworkflow.api.functions.FunctionDefinition;
import io.serverlessworkflow.api.types.CallOpenAPI;
import io.serverlessworkflow.api.types.CallTask;
import io.serverlessworkflow.api.types.Endpoint;
import io.serverlessworkflow.api.types.ExternalResource;
import io.serverlessworkflow.api.types.OpenAPIArguments;
import io.serverlessworkflow.api.types.Task;
import io.serverlessworkflow.api.types.UriTemplate;
import io.serverlessworkflow.api.types.Use;
import io.serverlessworkflow.api.types.UseFunctions;
import java.net.URI;
import org.openworkflow.migrationtool.report.MigrationReport.Category;
import org.openworkflow.migrationtool.report.MigrationReport.Severity;
import org.openworkflow.migrationtool.report.ReportCollector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Migrates 0.8 top-level {@code functions} definitions to 1.0 {@code use.functions}.
 *
 * <p>A 0.8 action refers to a function by name ({@code functionRef.refName}); the migrated action
 * becomes {@code call: <name>}. In 1.0 that name must be defined under {@code use.functions},
 * otherwise a runtime tries to load it as a URI and fails.
 *
 * <p>Mapping, by 0.8 function {@code type}:
 *
 * <ul>
 *   <li>{@code rest} (default): {@code operation} is {@code <document>#<operationId>} and becomes
 *       a {@code call: openapi} task.
 *   <li>everything else is reported and not emitted, because it has no faithful static 1.0
 *       equivalent: {@code asyncapi} (a 1.0 asyncapi call must carry a {@code message} or
 *       {@code subscription}, which only exist at call time in 0.8), {@code rpc},
 *       {@code graphql}, {@code odata}, {@code expression}, {@code custom}, and functions held in
 *       an external resource.
 * </ul>
 */
public final class FunctionDefs {

    private static final Logger log = LoggerFactory.getLogger(FunctionDefs.class);

    private FunctionDefs() {}

    /** @return the migrated {@code use} block, or {@code null} if nothing could be migrated. */
    public static Use build(io.serverlessworkflow.api.Workflow src) {
        if (src.getFunctions() == null) {
            return null;
        }

        String ref = src.getFunctions().getRefValue();
        if (ref != null) {
            ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature, "functions",
                    "Functions are defined in an external resource '" + ref
                            + "', which the migration tool cannot read; calls to them will not resolve.",
                    ref, null,
                    "Copy the function definitions into 'use.functions' (or reference them by URI).");
            return null;
        }

        if (src.getFunctions().getFunctionDefs() == null
                || src.getFunctions().getFunctionDefs().isEmpty()) {
            return null;
        }

        UseFunctions functions = new UseFunctions();
        for (FunctionDefinition def : src.getFunctions().getFunctionDefs()) {
            Task task = toTask(def);
            if (task != null) {
                functions.setAdditionalProperty(def.getName(), task);
            }
        }
        if (functions.getAdditionalProperties().isEmpty()) {
            return null;
        }
        return new Use().withFunctions(functions);
    }

    private static Task toTask(FunctionDefinition def) {
        String location = "functions[" + def.getName() + "]";
        FunctionDefinition.Type type = def.getType() != null ? def.getType() : FunctionDefinition.Type.REST;

        if (type != FunctionDefinition.Type.REST) {
            unsupported(location, def, "function type '" + type.value() + "' has no 1.0 equivalent");
            return null;
        }

        String operation = def.getOperation();
        int hash = operation == null ? -1 : operation.lastIndexOf('#');
        if (hash <= 0 || hash == operation.length() - 1) {
            unsupported(location, def, "operation '" + operation + "' is not of the form <document>#<operationId>");
            return null;
        }
        String document = operation.substring(0, hash);
        String operationId = operation.substring(hash + 1);

        ExternalResource resource;
        try {
            resource = new ExternalResource()
                    .withName(def.getName())
                    .withEndpoint(new Endpoint().withUriTemplate(new UriTemplate().withLiteralUri(URI.create(document))));
        } catch (IllegalArgumentException e) {
            unsupported(location, def, "document '" + document + "' is not a valid URI");
            return null;
        }

        log.info("Function '{}' -> openapi {}#{}", def.getName(), document, operationId);
        CallTask call = new CallTask().withCallOpenAPI(new CallOpenAPI()
                .withCall("openapi")
                .withWith(new OpenAPIArguments().withDocument(resource).withOperationId(operationId)));
        return new Task().withCallTask(call);
    }

    private static void unsupported(String location, FunctionDefinition def, String reason) {
        ReportCollector.get().addIssue(Severity.WARNING, Category.unsupported_feature, location,
                "Function '" + def.getName() + "' not migrated: " + reason + ".",
                def.getOperation(), null,
                "Define '" + def.getName() + "' manually under 'use.functions'.");
    }
}
