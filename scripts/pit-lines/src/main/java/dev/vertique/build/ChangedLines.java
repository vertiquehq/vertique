// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.build;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.pitest.bytecode.analysis.ClassTree;
import org.pitest.mutationtest.build.InterceptorParameters;
import org.pitest.mutationtest.build.InterceptorType;
import org.pitest.mutationtest.build.MutationInterceptor;
import org.pitest.mutationtest.build.MutationInterceptorFactory;
import org.pitest.mutationtest.engine.Mutater;
import org.pitest.mutationtest.engine.MutationDetails;
import org.pitest.plugin.Feature;

/** Applies the same source-file and line selection as the PR report, ahead of test execution. */
public final class ChangedLines implements MutationInterceptorFactory {
    @Override
    public String description() {
        return "Run mutations on added lines";
    }

    @Override
    public Feature provides() {
        return Feature.named("CHANGEDLINES").withOnByDefault(true).withDescription(description());
    }

    @Override
    public MutationInterceptor createInterceptor(InterceptorParameters params) {
        Map<String, Set<Integer>> lines = new HashMap<>();
        try {
            for (String row : Files.readAllLines(Path.of(System.getenv("PIT_LINE_FILE")))) {
                int split = row.lastIndexOf(':');
                lines.computeIfAbsent(row.substring(0, split), key -> new HashSet<>())
                        .add(Integer.parseInt(row.substring(split + 1)));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("Empty changed-line selection");
        }
        return new Filter(lines);
    }

    static boolean keep(Map<String, Set<Integer>> lines, String internalName, String filename, int line) {
        String file = internalName.substring(0, internalName.lastIndexOf('/') + 1) + filename;
        Set<Integer> added = lines.get(file);
        // Retain ambiguous source positions for the ordinary report to evaluate.
        return added == null || line <= 0 || added.contains(line);
    }

    private record Filter(Map<String, Set<Integer>> lines) implements MutationInterceptor {
        @Override
        public InterceptorType type() {
            return InterceptorType.PRE_SCAN_FILTER;
        }

        @Override
        public void begin(ClassTree clazz) {}

        @Override
        public Collection<MutationDetails> intercept(Collection<MutationDetails> mutations, Mutater mutater) {
            var result = new ArrayList<>(mutations);
            result.removeIf(mutation -> !keep(
                    lines, mutation.getClassName().asInternalName(), mutation.getFilename(), mutation.getLineNumber()));
            return result;
        }

        @Override
        public void end() {}
    }
}
