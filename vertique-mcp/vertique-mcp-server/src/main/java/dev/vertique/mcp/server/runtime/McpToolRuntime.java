// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server.runtime;

import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.core.input.InputFieldNameResolver;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.json.JacksonFieldNameResolver;
import dev.vertique.mcp.tool.McpStructuredOutputWriter;
import dev.vertique.mcp.tool.McpToolDescriptor;
import jakarta.annotation.Nullable;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * The immutable schema-and-profile binding one generated invoker obtains during composition.
 *
 * <p>An instance privately retains the validating descriptor built once at composition and the
 * resolved effective {@link JsonProfileCodec}. Arguments are converted, wire names projected and
 * structured results written only through that profile's operations; the profile is never exposed,
 * never replaced, and never re-resolved on the request path. Application code neither constructs nor
 * calls this type: {@link McpToolRuntimeFactory#create} is its only construction path.
 *
 * @param <I> the generated input-carrier record type of the owning tool
 */
public final class McpToolRuntime<I> implements McpStructuredOutputWriter {

    private final McpToolDescriptor descriptor;
    private final JsonProfileCodec profile;
    private final Class<I> inputCarrierType;
    private final InputFieldNameResolver fieldNameResolver;

    /**
     * Binds one tool's descriptor to its resolved effective JSON profile.
     *
     * @param descriptor the descriptor built once during composition
     * @param profile the resolved effective profile
     * @param inputCarrierType the generated input-carrier record type
     */
    McpToolRuntime(McpToolDescriptor descriptor, JsonProfileCodec profile, Class<I> inputCarrierType) {
        this.descriptor = descriptor;
        this.profile = profile;
        this.inputCarrierType = inputCarrierType;
        this.fieldNameResolver = JacksonFieldNameResolver.forProfile(profile);
    }

    /**
     * Returns the immutable descriptor published for this tool.
     *
     * @return the descriptor built once during composition
     */
    public McpToolDescriptor descriptor() {
        return descriptor;
    }

    /**
     * Materializes the typed input carrier from the server-validated, post-processing argument tree
     * through the effective profile's {@link JsonProfileCodec#convert conversion}.
     *
     * @param normalizedArguments the schema-validated and input-processed argument tree
     * @return the materialized input carrier
     * @throws dev.vertique.core.json.JsonCodecException if the profile cannot convert the arguments to
     *     the carrier; the generated invoker answers it as invalid tool arguments
     */
    public I materializeArguments(Map<String, Object> normalizedArguments) {
        Objects.requireNonNull(normalizedArguments, "normalizedArguments");
        return profile.convert(normalizedArguments, inputCarrierType);
    }

    /**
     * The wire property name the generated {@code OptionalProbe} canary's sole component carries.
     */
    private static final String OPTIONAL_PROBE_PROPERTY = "value";

    /** The value the "present" probe case supplies, and the exact value a correct profile must return. */
    private static final String OPTIONAL_PROBE_PRESENT_VALUE = "vertique-mcp-optional-probe";

    /**
     * Behaviorally proves that this tool's effective JSON profile materializes
     * {@code Optional<T>} the way an {@code Optional<T>} tool parameter's contract requires: an
     * omitted property and an explicit JSON {@code null} both resolve to {@code
     * Optional.empty()}, and a present property resolves to {@code Optional.of(value)}.
     *
     * <p>Called once, during composition, from the constructor of every generated invoker whose tool
     * declares at least one {@code Optional<T>} parameter, against the generated same-package {@code
     * OptionalProbe} canary record — never inferred from which module ids are registered. A profile
     * that cannot materialize {@code Optional} correctly fails composition here, before the
     * tool ever mounts, rather than surfacing as silently-wrong {@code Optional} arguments at request
     * time.
     *
     * @param <P> the generated {@code OptionalProbe} carrier type
     * @param probeType the generated {@code OptionalProbe} class, materialized through this runtime's
     *     effective profile exactly as the tool's real {@code Input} carrier is; must not be
     *     {@code null}
     * @param valueAccessor the probe's generated {@code value()} accessor; must not be {@code null}
     * @throws ConfigurationException if the effective profile does not materialize
     *     {@code Optional<T>} correctly for the omitted, explicit-null, or present case
     */
    public <P> void verifyOptionalMaterialization(Class<P> probeType, Function<P, Optional<?>> valueAccessor) {
        Objects.requireNonNull(probeType, "probeType");
        Objects.requireNonNull(valueAccessor, "valueAccessor");
        try {
            requireEmpty(valueAccessor.apply(profile.convert(Map.of(), probeType)), "an omitted");

            Map<String, Object> explicitNullArguments = new HashMap<>();
            explicitNullArguments.put(OPTIONAL_PROBE_PROPERTY, null);
            requireEmpty(valueAccessor.apply(profile.convert(explicitNullArguments, probeType)), "an explicit-null");

            Optional<?> present = valueAccessor.apply(
                    profile.convert(Map.of(OPTIONAL_PROBE_PROPERTY, OPTIONAL_PROBE_PRESENT_VALUE), probeType));
            if (!present.equals(Optional.of(OPTIONAL_PROBE_PRESENT_VALUE))) {
                throw materializationFailure("a present Optional<T> argument materialized as " + present
                        + " instead of Optional.of(\"" + OPTIONAL_PROBE_PRESENT_VALUE + "\")");
            }
        } catch (ConfigurationException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ConfigurationException(
                    materializationFailureMessage(
                            "Optional<T> materialization threw " + e.getClass().getName() + ": " + e.getMessage()),
                    e);
        }
    }

    private void requireEmpty(@Nullable Optional<?> result, String caseLabel) {
        if (result == null || result.isPresent()) {
            throw materializationFailure(
                    caseLabel + " Optional<T> argument materialized as " + result + " instead of Optional.empty()");
        }
    }

    private ConfigurationException materializationFailure(String detail) {
        return new ConfigurationException(materializationFailureMessage(detail));
    }

    private String materializationFailureMessage(String detail) {
        return "MCP tool '" + descriptor.name() + "': the effective JSON profile mapper cannot materialize "
                + "Optional<T> arguments correctly (" + detail + "). Optional-materialization capability is "
                + "proven behaviorally, never inferred from registered module ids.";
    }

    /**
     * Returns the wire-to-Java field name projection of this tool's effective profile, composed once
     * during composition through {@link JacksonFieldNameResolver#forProfile(JsonProfileCodec)} and reused
     * for every request.
     *
     * <p>The generated invoker's {@code prepare()} passes this resolver to {@code
     * InputObjectProcessor#processInput} and, once during composition, to {@code
     * InputObjectProcessor#precomputeFieldNameResolution} for the input carrier type — the same
     * resolver instance both times, so its per-type projection cache is composed exactly once.
     *
     * @return the effective profile's field name resolver; never {@code null}
     */
    public InputFieldNameResolver fieldNameResolver() {
        return fieldNameResolver;
    }

    /**
     * Writes a structured tool result through this runtime's effective profile's
     * {@link JsonProfileCodec#encodeTo(Object, OutputStream)}.
     *
     * <p>The dispatcher owns and supplies the bounded destination, then reparses only the produced
     * bytes for validation, observation, and envelope encoding. This runtime never exposes its profile
     * or materializes an unbounded intermediate tree. A non-finite number follows the profile: a
     * profile that refuses to write it fails the write, and one that writes it as a JSON string passes
     * that string on. An exception the destination throws, such as the dispatcher's byte cap, reaches
     * the caller unwrapped at any output size.
     */
    @Override
    public void write(Object value, OutputStream destination) throws IOException {
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(destination, "destination");
        profile.encodeTo(value, destination);
    }
}
