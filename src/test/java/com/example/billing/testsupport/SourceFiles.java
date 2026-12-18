package com.example.billing.testsupport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Reads Java sources of the project for import and usage checks.
 */
public final class SourceFiles {

    private SourceFiles() {
    }

    /**
     * Source texts under {@code root}, keyed by their path relative to it with {@code /} separators.
     */
    public static Map<String, String> read(Path root) {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(p -> p.toString().endsWith(".java"))
                    .collect(Collectors.toMap(p -> root.relativize(p).toString().replace('\\', '/'), SourceFiles::text));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public static String text(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
