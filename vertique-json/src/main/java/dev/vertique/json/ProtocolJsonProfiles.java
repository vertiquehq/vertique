// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import java.util.Objects;

/**
 * INTERNAL framework seam, public only for use across framework modules; outside the maturity promise and
 * subject to change without notice. Applications never reference it.
 *
 * <p>Fixed protocol JSON setups: a strict request reader, an output writer and a result reader. Each setup
 * owns an independent mapper and a fixed id under the reserved {@value #RESERVED_ID_PREFIX} prefix. The
 * factories register nothing, no registry lists these ids, and no process codec reaches them, so installing
 * or configuring an application profile never changes how a setup reads or writes.
 */
public final class ProtocolJsonProfiles {

    /** The id prefix reserved for these setups; the profile registry refuses an application id starting with it. */
    static final String RESERVED_ID_PREFIX = "vertique-protocol-";

    private static final JsonProfileId REQUEST_ID = JsonProfileId.of(RESERVED_ID_PREFIX + "request");
    private static final JsonProfileId OUTPUT_ID = JsonProfileId.of(RESERVED_ID_PREFIX + "output");
    private static final JsonProfileId RESULT_ID = JsonProfileId.of(RESERVED_ID_PREFIX + "result");

    private static final JsonProfileCodec OUTPUT = Jackson2JsonProfiles.of(OUTPUT_ID, buildOutputMapper());

    private ProtocolJsonProfiles() {}

    /**
     * Returns a request reader: the built-in {@code vertique-strict} recipe, built afresh and never looked up
     * as a registered profile, with {@code limits} applied.
     *
     * <p>A repeated key, a trailing token and a decimal whose scale magnitude exceeds 1,000 are refused. A decode
     * to {@code Object} yields a top-level {@code JsonObject} or {@code JsonArray} whose nested values are
     * {@code LinkedHashMap}, {@code ArrayList}, {@code String}, {@code Boolean}, {@code Integer}, {@code Long},
     * {@code BigInteger}, {@code BigDecimal} or {@code null}, converted without recursion proportional to depth.
     * UTF-8 validation stays with the caller.
     *
     * @param limits the read limits to apply; must not be {@code null}
     * @return a new request reader under the id {@code vertique-protocol-request}
     */
    public static JsonProfileCodec request(JsonReadLimits limits) {
        Objects.requireNonNull(limits, "limits must not be null");
        return Jackson2JsonProfiles.of(REQUEST_ID, VertiqueStrictJsonProfileCodec.buildMapper(limits));
    }

    /**
     * Returns the output writer: decimals are written as plain numbers, a non-finite number as a bare token,
     * insertion order is kept and the output is compact; floats are read as {@code Double}. Vert.x's Jackson
     * module is registered so {@code JsonObject} and {@code JsonArray} write natively.
     *
     * @return the shared, immutable output writer under the id {@code vertique-protocol-output}
     */
    public static JsonProfileCodec output() {
        return OUTPUT;
    }

    /**
     * Returns a result reader: decimals are read as exact {@code BigDecimal} and every limit in {@code limits}
     * applies.
     *
     * @param limits the read limits to apply; must not be {@code null}
     * @return a new result reader under the id {@code vertique-protocol-result}
     */
    public static JsonProfileCodec result(JsonReadLimits limits) {
        Objects.requireNonNull(limits, "limits must not be null");
        StreamReadConstraints constraints = StreamReadConstraints.builder()
                .maxNestingDepth(limits.maxNestingDepth())
                .maxNumberLength(limits.maxNumberLength())
                .maxStringLength(limits.maxStringLength())
                .maxNameLength(limits.maxNameLength())
                .maxDocumentLength(limits.maxDocumentLength())
                .maxTokenCount(limits.maxTokenCount())
                .build();
        JsonFactory factory =
                JsonFactory.builder().streamReadConstraints(constraints).build();
        ObjectMapper mapper = JsonMapper.builder(factory)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .addModule(VertxJsonSupport.module())
                .build();
        return Jackson2JsonProfiles.of(RESULT_ID, mapper);
    }

    private static ObjectMapper buildOutputMapper() {
        return JsonMapper.builder()
                .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
                // A non-finite number stays an unquoted token, so a strict reparse refuses it.
                .disable(JsonWriteFeature.WRITE_NAN_AS_STRINGS)
                .addModule(VertxJsonSupport.module())
                .build();
    }
}
