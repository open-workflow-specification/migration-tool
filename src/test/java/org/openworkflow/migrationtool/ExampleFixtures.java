package org.openworkflow.migrationtool;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.stream.Stream;

/** Locates the spec example fixtures under {@code src/test/resources/examples}. */
final class ExampleFixtures {

    static final Path ROOT = Paths.get("src/test/resources/examples");

    /**
     * 0.8.x examples extracted from the 0.8.x examples README. These are migration INPUTS.
     * Mostly {@code .yaml}; a few are {@code .json} where the README's YAML block is malformed.
     */
    static final Path V08 = ROOT.resolve("v0.8");

    /** Examples from the spec repository's {@code main} branch. Known-good 1.0 documents. */
    static final Path V10 = ROOT.resolve("v1.0");

    private ExampleFixtures() {}

    static Stream<Path> files(Path dir) {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> {
                        String n = p.getFileName().toString();
                        return n.endsWith(".yaml") || n.endsWith(".json");
                    })
                    .sorted()
                    .toList()
                    .stream();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Companion files (external function/event definitions such as {@code functiondefs.json}) live
     * beside the workflows that reference them but are not workflows themselves.
     */
    private static boolean isWorkflow(Path p) {
        try {
            return Files.readString(p).contains("specVersion");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Stream<Path> v08() {
        return files(V08).filter(ExampleFixtures::isWorkflow);
    }

    static Stream<Path> v10() {
        return files(V10);
    }
}
