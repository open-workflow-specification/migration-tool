package org.openworkflow.migrationtool.sdk8;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Runs the real, already-built migration CLI jar as a subprocess, as a user would, and returns the
 * produced 1.0 document. The jar is a Java 17 artifact; it runs unchanged on the Java 21+ JVM
 * these tests need.
 */
final class MigratedWorkflows {

    static final Path JAR = Paths.get(System.getProperty("migration.jar", "../target/spec-convert.jar"));
    static final Path EXAMPLES =
            Paths.get(System.getProperty("migration.examples", "../src/test/resources/examples/v0.8"));

    private MigratedWorkflows() {}

    static List<Path> inputs() {
        assumeTrue(Files.isRegularFile(JAR),
                "CLI jar not found at " + JAR.toAbsolutePath().normalize() + ": run `mvn package` in the repository root first");
        try (Stream<Path> s = Files.list(EXAMPLES)) {
            return s.filter(p -> p.toString().endsWith(".yaml") || p.toString().endsWith(".json"))
                    .filter(MigratedWorkflows::isWorkflow)
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Companion files (external function/event definitions) sit beside the workflows but are not workflows. */
    private static boolean isWorkflow(Path p) {
        try {
            return Files.readString(p).contains("specVersion");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Migrates {@code input} into {@code outDir} and returns the path of the 1.0 document. */
    static Path migrate(Path input, Path outDir) throws IOException, InterruptedException {
        String stem = input.getFileName().toString().replaceFirst("\\.[^.]+$", "");
        Path out = outDir.resolve(stem + "-1.0.yaml");
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();

        Process p = new ProcessBuilder(java, "-jar", JAR.toString(), input.toString(), "-o", out.toString())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("migration timed out for " + input);
        }
        if (!Files.isRegularFile(out)) {
            throw new IllegalStateException("migration of " + input.getFileName() + " produced no output (exit " + p.exitValue() + ")");
        }
        return out;
    }
}
