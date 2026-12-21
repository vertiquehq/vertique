// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.extension;

import dev.vertique.core.scope.ScopeKey;
import dev.vertique.workflow.definition.schema.ExtensionStep;
import dev.vertique.workflow.definition.validator.Violation;
import dev.vertique.workflow.definition.validator.WorkflowDefinitionLoadException;
import dev.vertique.workflow.definition.validator.WorkflowDefinitionViolations;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowStep;
import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.types.WorkflowTypeNames;
import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

/** INTERNAL immutable application registry for document validation. */
@Singleton
public final class ExtensionRegistry {
    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private final Map<Key, Grant<?>> grants;

    /** @param contributors host contributions collected once at startup */
    @Inject
    public ExtensionRegistry(Set<WorkflowDocumentExtensionContributor> contributors) {
        Map<Key, Grant<?>> entries = new HashMap<>();
        for (var contributor : contributors) {
            var registrar = new Registrar(entries);
            try {
                contributor.contribute(registrar);
                if (registrar.failed) throw invalid();
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable ignored) {
                // Only report the trusted key recorded by the registrar, never contributor text.
                throw registrar.failure();
            } finally {
                registrar.closed = true;
            }
        }
        grants = Map.copyOf(entries);
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid document extension registration");
    }

    static boolean name(String value) {
        return value != null && NAME.matcher(value).matches();
    }

    static boolean qualified(String kind) {
        if (kind == null || kind.length() > 128 || !kind.contains(".")) return false;
        for (String segment : kind.split("\\.", -1)) if (!name(segment)) return false;
        return true;
    }

    private record Key(String scope, String kind, int version) {}

    record Grant<S>(
            Class<S> stateType,
            Map<String, ScalarType> fields,
            Set<String> exits,
            Map<String, Class<?>> serviceReplies,
            Function<ExtensionInput, WorkflowStep<S>> factory) {
        Grant {
            fields = Map.copyOf(fields);
            exits = Set.copyOf(exits);
            serviceReplies = Map.copyOf(serviceReplies);
            Objects.requireNonNull(factory);
            if (stateType.isPrimitive()
                    || fields.size() > 16
                    || exits.isEmpty()
                    || exits.size() > 16
                    || !fields.keySet().stream().allMatch(ExtensionRegistry::name)
                    || !exits.stream().allMatch(ExtensionRegistry::name)) throw invalid();
            serviceReplies.forEach((service, reply) -> {
                if (service.isBlank() || reply.isPrimitive()) throw invalid();
            });
        }
    }

    private static final class Registrar implements WorkflowDocumentExtensionRegistrar {
        private final Thread owner = Thread.currentThread();
        private final Map<Key, Grant<?>> entries;
        private boolean closed;
        private boolean failed;
        private Key duplicate;

        private IllegalStateException failure() {
            if (duplicate == null) return invalid();
            return new IllegalStateException("Duplicate document extension registration for scope " + duplicate.scope()
                    + ", kind " + duplicate.kind() + ", version " + duplicate.version());
        }

        Registrar(Map<Key, Grant<?>> entries) {
            this.entries = entries;
        }

        /** Exceptions thrown by this callback propagate and are fatal to the enclosing operation;
         * processing does not continue. */
        @Override
        public <S> void register(
                String scopeKey,
                String kind,
                int version,
                Class<S> stateType,
                Map<String, ScalarType> fields,
                Set<String> exits,
                Map<String, Class<?>> serviceReplies,
                Function<ExtensionInput, WorkflowStep<S>> factory) {
            if (Thread.currentThread() != owner || closed || failed) throw invalid();
            failed = true;
            try {
                var key = new Key(ScopeKey.requireValid(scopeKey), kind, version);
                if (!qualified(kind) || version < 1) throw invalid();
                var grant = new Grant<>(stateType, fields, exits, serviceReplies, factory);
                if (entries.putIfAbsent(key, grant) != null) {
                    duplicate = key;
                    throw invalid();
                }
                failed = false;
            } catch (RuntimeException failure) {
                throw invalid();
            }
        }
    }

    /**
     * INTERNAL check for one placement. Only the validator may publish the complete binding set.
     * @param scope trusted scope or null for an unscoped load
     * @param definition definition id
     * @param version definition version
     * @param step parsed placement
     * @param index zero-based document step index
     * @param ordinal one-based placement count
     * @param state resolved state type
     * @param ids allowed top-level exit destinations
     * @param violations document validation aggregate
     * @return the checked placement or null if invalid
     */
    @Nullable
    public Binding<?> check(
            @Nullable String scope,
            String definition,
            long version,
            ExtensionStep step,
            int index,
            int ordinal,
            @Nullable Class<?> state,
            Set<String> ids,
            List<Violation> violations) {
        var check = new PlacementCheck(definition, version, step, index, violations);
        if (scope == null) {
            check.unavailable();
            return null;
        }
        int before = violations.size();
        if (!check.header(ordinal)) return null;
        var grant = grants.get(new Key(scope, step.kind(), step.version()));
        if (grant == null) {
            check.unavailable();
            return null;
        }
        check.arguments(grant, state, ids);
        return state != null && violations.size() == before
                ? new Binding<>(grant, step, definition, version, index)
                : null;
    }

    /** INTERNAL checked placement retained by the compiled definition.
     * @param <S> exact state type */
    public static final class Binding<S> {
        final Grant<S> grant;
        final ExtensionStep step;
        final ExtensionInput input;
        private final String definition;
        private final long version;
        private final int index;

        WorkflowDefinitionLoadException error(String code, String path, String reason) {
            var violation = new Violation(
                    definition, version, step.id(), null, code, "steps[" + index + "]" + path + ": " + reason);
            return new WorkflowDefinitionLoadException(new WorkflowDefinitionViolations(List.of(violation)));
        }

        /**
         * INTERNAL create the placement used on each native build.
         * @param stateType resolved state class
         * @param typeNames reader's type-name index
         * @param hostIds immutable set of occupied node ids
         * @return a synchronous placement that creates a fresh guard for each build
         */
        @SuppressWarnings("unchecked")
        public Consumer<WorkflowBuilder<?>> placement(
                Class<?> stateType, WorkflowTypeNames typeNames, Set<String> hostIds) {
            if (grant.stateType() != stateType) throw new WorkflowDefinitionException("Incompatible extension state");
            // The compiler initializes this builder with the exact state class checked above.
            return builder -> new DocumentStepContext<>(this, typeNames, hostIds).place((WorkflowBuilder<S>) builder);
        }

        Binding(Grant<S> grant, ExtensionStep step, String definition, long version, int index) {
            this.definition = definition;
            this.version = version;
            this.index = index;
            this.grant = grant;
            this.step = step;
            this.input = new CheckedInput(step);
        }
    }
}
