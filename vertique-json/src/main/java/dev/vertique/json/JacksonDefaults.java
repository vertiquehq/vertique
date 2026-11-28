// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Applies the framework's JSON recipes to an {@link ObjectMapper}, in two composable halves.
 *
 * <ul>
 *   <li>{@link #applySystem(ObjectMapper)} — the <strong>baseline</strong> recipe backing the
 *       reserved {@code system} profile: type support only ({@code Jdk8Module},
 *       {@code JavaTimeModule}, ISO-8601 dates, Vert.x's Jackson module re-registered last), the
 *       raw Vert.x factory's {@code StreamReadConstraints}, and rejection of text after the JSON value
 *       ({@code FAIL_ON_TRAILING_TOKENS}). It carries <strong>no</strong>
 *       inclusion, number, or enum opinion, so a mapper seeded from Vert.x's own mapper stays
 *       byte-identical to it when writing every type it could already handle — except
 *       {@code java.util.Date}/{@code Calendar}, which move from epoch millis to ISO-8601 (a
 *       recorded, pinned delta: date support is the point of the recipe).</li>
 *   <li>{@link #applyOpinionated(ObjectMapper)} — the framework's <strong>opinions</strong> on top:
 *       {@code NON_NULL} default property inclusion, {@code NON_ABSENT} for the four
 *       {@code Optional*} types, {@code USE_BIG_DECIMAL_FOR_FLOATS}, and
 *       {@code READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE}.</li>
 *   <li>{@link #apply(ObjectMapper)} — the existing public entry point, exactly
 *       {@code applySystem} followed by {@code applyOpinionated}. It remains the definition of the
 *       {@code vertique} profile.</li>
 * </ul>
 *
 * <p>The defaults applied by {@link #apply(ObjectMapper)} are:
 * <ol>
 *   <li>Unknown enum string → annotated {@code @JsonEnumDefaultValue} constant
 *       ({@code READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE} enabled).</li>
 *   <li>{@code java.time} types → ISO-8601 strings with original offset/zone preserved
 *       ({@code JavaTimeModule} registered; {@code WRITE_DATES_AS_TIMESTAMPS} disabled;
 *       {@code ADJUST_DATES_TO_CONTEXT_TIME_ZONE} disabled; {@code VertxModule} re-registered
 *       last so Vert.x's {@code Instant} serializer stays authoritative).</li>
 *   <li>Decimal JSON numbers → {@link java.math.BigDecimal}
 *       ({@code USE_BIG_DECIMAL_FOR_FLOATS} enabled).</li>
 *   <li>Null-valued fields omitted on serialization
 *       ({@code SerializationInclusion.NON_NULL}).</li>
 *   <li>JDK8 {@link java.util.Optional}, {@link java.util.OptionalInt}, {@link java.util.OptionalLong}
 *       and {@link java.util.OptionalDouble} serialize/deserialize as their contained value
 *       ({@code Jdk8Module} registered). The module's {@code java.util.stream} support is
 *       <strong>serialize-only</strong> — a {@link java.util.stream.Stream} field writes as a JSON
 *       array, but stream deserialization is deliberately not provided (streams are one-shot, so
 *       binding one back from JSON has no safe semantics).</li>
 *   <li>Empty optionals omitted on serialization (per-type {@code NON_ABSENT} inclusion overrides for
 *       the four {@code Optional*} types) — see the narrowed contract below.</li>
 * </ol>
 *
 * <p>Items 2 and 5 belong to the baseline half ({@code applySystem}); items 1, 3, 4 and 6 belong to
 * the opinionated half ({@code applyOpinionated}).
 *
 * <p><strong>Empty-optional omission is narrowed to bean/record properties.</strong> Precisely:
 * <ul>
 *   <li>An empty optional held in a bean or record <em>property</em> is omitted from the output.</li>
 *   <li>A <em>root-level</em> empty optional serializes as JSON {@code null} (there is no property to
 *       omit).</li>
 *   <li>An empty optional <em>inside a collection or as a map value</em> serializes as a {@code null}
 *       element/value — element inclusion is not governed by the property-level override.</li>
 *   <li>A missing JSON property binds to {@code Optional.empty()} only through <em>creator/record</em>
 *       binding; on a mutable POJO an unset setter/field is left at its Java {@code null} default. An
 *       <em>explicit</em> JSON {@code null} binds to {@code Optional.empty()} on both shapes.</li>
 *   <li>An explicit {@code @JsonInclude} on a property wins over the config override — e.g.
 *       {@code @JsonInclude(ALWAYS)} makes an empty optional serialize as JSON {@code null}.</li>
 * </ul>
 *
 * <p>This helper does <strong>not</strong> alter {@link java.math.BigDecimal} serialization (stays
 * the Jackson-default JSON number) or {@link String} coercion (stays Jackson-default coercion), so
 * those types round-trip through a mapper configured only by this class with no wire-shape change.
 * Optional-typed record/creator properties are likewise symmetric; {@code java.util.stream} types are
 * the one deliberately asymmetric (serialize-only) case. The opt-in serdes
 * ({@link BigDecimalAsStringSerializer}, {@link BigDecimalStrictStringDeserializer},
 * {@link StrictStringDeserializer}) are deliberately <strong>not</strong> registered here.
 *
 * <p>The only <strong>persistent</strong> changes this helper makes are the six defaults listed
 * above plus the {@code StreamReadConstraints} copy and {@code FAIL_ON_TRAILING_TOKENS}. {@code MapperFeature.IGNORE_DUPLICATE_MODULE_REGISTRATIONS}
 * is toggled off transiently to force the final {@code VertxModule} re-registration to win, then
 * restored to the value it had on entry — a caller who deliberately disabled that feature keeps it
 * disabled.
 *
 * <p>The {@code system} built-in profile is exactly the output of
 * {@code JacksonDefaults.applySystem(DatabindCodec.mapper().copy())}; the {@code vertique} built-in
 * profile is exactly the output of {@code JacksonDefaults.apply(new ObjectMapper())}. The
 * <strong>sanctioned seed for an application profile</strong> is
 * {@code JacksonDefaults.applySystem(new ObjectMapper())}, then whatever the application needs.
 */
public final class JacksonDefaults {

    private JacksonDefaults() {}

    /**
     * Applies the <strong>baseline</strong> ({@code system}) recipe to {@code mapper} and returns the
     * same instance (mutates and returns). This is type support only — no inclusion, number, or enum
     * opinion is applied, so a mapper seeded from Vert.x's own mapper keeps Vert.x's wire shape for
     * every type it could already handle.
     *
     * <p>Applied in order:
     * <ol>
     *   <li>Register {@link JavaTimeModule} (ISO-8601 for the full {@code java.time} set).</li>
     *   <li>Disable {@code WRITE_DATES_AS_TIMESTAMPS} (emit ISO-8601 strings, not numeric arrays —
     *       this is also what moves {@code java.util.Date}/{@code Calendar} from epoch millis to
     *       ISO-8601, the one recorded delta from the raw Vert.x mapper).</li>
     *   <li>Disable {@code ADJUST_DATES_TO_CONTEXT_TIME_ZONE} (preserve the original offset/zone on
     *       deserialization; a deserialized {@code OffsetDateTime} keeps its {@code +02:00}, not UTC).</li>
     *   <li>Register {@code Jdk8Module} ({@link java.util.Optional}, {@link java.util.OptionalInt},
     *       {@link java.util.OptionalLong}, {@link java.util.OptionalDouble} serialize/deserialize as
     *       their contained value; {@code java.util.stream} types are <strong>serialize-only</strong>,
     *       deserialization deliberately not provided). Registered <em>before</em> the {@code VertxModule}
     *       re-registration below so Vert.x's {@code Instant} serializer stays authoritative.</li>
     *   <li>Copy the raw Vert.x factory's {@link StreamReadConstraints} onto this mapper's factory, so
     *       an operator's {@code vertx.jackson.defaultRead*} limits hold for every mapper built from
     *       this recipe — including one seeded from a fresh {@link ObjectMapper}, which would
     *       otherwise carry Jackson's stock limits.</li>
     *   <li>Enable {@code FAIL_ON_TRAILING_TOKENS}, so a body such as {@code {"a":1} junk} is rejected
     *       instead of its tail being ignored. Vert.x's own {@code Json.decodeValue} and
     *       {@code JsonObject} parsing already reject trailing tokens; this makes every mapper built
     *       from the recipe, including those that parse a body directly, agree with it. A
     *       {@code JsonObject} or {@code JsonArray} <em>member</em> of a bound type is unaffected:
     *       the module registered in the next step reads it as part of the enclosing read.</li>
     *   <li>Re-register {@link VertxJsonSupport#module()} <strong>last</strong> so that Vert.x's
     *       {@code Instant} serializer overrides the one from {@code JavaTimeModule} — keeping
     * {@code Instant} output byte-identical to the raw Vert.x mapper.
     *       Because {@code MapperFeature.IGNORE_DUPLICATE_MODULE_REGISTRATIONS} is ON by default, the
     *       final registration is wrapped in a temporary toggle of that feature so it still takes effect
     *       even when a caller had already registered {@code VertxModule} on the mapper — otherwise the
     *       re-registration would be a silent no-op and jsr310's serializer would stay authoritative.
     * The toggle is scoped to this one registration and the feature is restored in a
     *       {@code finally} block to the value it had on entry.</li>
     * </ol>
     *
     * @param mapper the {@link ObjectMapper} to configure; must not be {@code null}
     * @return the same {@code mapper} instance, now carrying the baseline recipe
     */
    public static ObjectMapper applySystem(ObjectMapper mapper) {
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE);
        // JDK8 Optional/OptionalInt/OptionalLong/OptionalDouble ser+deser (java.util.stream types are
        // serialize-only). Registered BEFORE the VertxModule re-registration below so that Vert.x's
        // Instant serializer stays authoritative.
        mapper.registerModule(new Jdk8Module());
        // Carry the raw Vert.x factory's stream-read limits explicitly. A copy() of Vert.x's mapper
        // already inherits them, but a fresh ObjectMapper does not — and the operator-tuned
        // vertx.jackson.defaultRead* limits must hold for every mapper built from this recipe.
        // SystemJsonProfileCodec is the single file in this package that reads Vert.x's raw mapper.
        mapper.getFactory().setStreamReadConstraints(SystemJsonProfileCodec.rawStreamReadConstraints());
        // Text after the JSON value is a malformed document, not a document with a tail to ignore.
        mapper.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        // Re-register VertxModule LAST so Vert.x's Instant/JsonObject/Buffer serializers remain
        // authoritative — they override JavaTimeModule's Instant serializer.
        //
        // MapperFeature.IGNORE_DUPLICATE_MODULE_REGISTRATIONS is ON by default, so if a CALLER already
        // registered VertxJsonSupport.module() on this mapper before calling applySystem(), a plain
        // registerModule(VertxModule) here would be a silent no-op — leaving JavaTimeModule's jsr310
        // Instant serializer authoritative instead of Vert.x's. Temporarily disable dedup so this final
        // registration always re-applies Vert.x's serializers (making them win), then restore the
        // feature to the value it had on entry. The toggle is scoped to this single registration; a
        // caller who deliberately disabled dedup keeps it disabled (we never force it back to true).
        //
        // Jackson records a module's type id in getRegisteredModuleIds() only when dedup is ENABLED at
        // registration time. The process-codec install guard reads that set to prove VertxModule is
        // present, so register once with dedup on (records the id; a no-op on a mapper that already
        // carries it) before the dedup-off re-registration below that makes Vert.x's serializers win.
        boolean origDedup = mapper.isEnabled(MapperFeature.IGNORE_DUPLICATE_MODULE_REGISTRATIONS);
        try {
            mapper.configure(MapperFeature.IGNORE_DUPLICATE_MODULE_REGISTRATIONS, true);
            mapper.registerModule(VertxJsonSupport.module());
            mapper.configure(MapperFeature.IGNORE_DUPLICATE_MODULE_REGISTRATIONS, false);
            mapper.registerModule(VertxJsonSupport.module());
        } finally {
            mapper.configure(MapperFeature.IGNORE_DUPLICATE_MODULE_REGISTRATIONS, origDedup);
        }
        return mapper;
    }

    /**
     * Applies the framework's <strong>opinions</strong> to {@code mapper} and returns the same
     * instance (mutates and returns). Intended to be layered on
     * {@link #applySystem(ObjectMapper)}; it registers no module and changes no type support.
     *
     * <p>Applied in order:
     * <ol>
     *   <li>Set a per-type {@link JsonInclude.Include#NON_ABSENT} inclusion override
     *       ({@code configOverride}) on each of the four {@code Optional*} types, so an empty optional is
     *       omitted from a serialized bean/record property. {@code NON_ABSENT} (rather than
     *       {@code NON_NULL}) is what reaches inside the reference type — {@code NON_NULL} would only
     *       suppress a {@code null} {@code Optional} <em>reference</em>. The value-inclusion slot stays at
     *       {@code USE_DEFAULTS} so the mapper-wide {@code NON_NULL} inclusion keeps governing contained
     *       values. Omission is narrowed to properties: a root-level empty optional serializes as JSON
     *       {@code null}, an empty optional inside a collection or as a map value serializes as a
     *       {@code null} element/value, and an explicit {@code @JsonInclude} on a property wins over this
     *       override. Missing properties bind to {@code Optional.empty()} through creator/record binding;
     *       an unset mutable-POJO setter/field stays Java {@code null}.</li>
     *   <li>Enable {@code READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE} (unknown enum strings map to
     *       the {@code @JsonEnumDefaultValue}-annotated constant; enums without that annotation still
     *       reject unknown values).</li>
     *   <li>Enable {@code USE_BIG_DECIMAL_FOR_FLOATS} (decimal JSON numbers bind to
     *       {@link java.math.BigDecimal} instead of {@code double}, preserving precision).</li>
     *   <li>Set serialization inclusion to {@link JsonInclude.Include#NON_NULL} (null fields omitted).</li>
     * </ol>
     *
     * @param mapper the {@link ObjectMapper} to configure; must not be {@code null}
     * @return the same {@code mapper} instance, now carrying the framework's opinions
     */
    public static ObjectMapper applyOpinionated(ObjectMapper mapper) {
        // Empty optionals are omitted from bean/record properties. NON_ABSENT (not NON_NULL) is what
        // reaches "inside" the reference type: NON_NULL only suppresses a null Optional reference,
        // while NON_ABSENT also suppresses a present-but-empty Optional. The value-inclusion slot is
        // left at USE_DEFAULTS so the mapper-wide NON_NULL inclusion continues to govern contained
        // values (e.g. map entries / content of the optional's type).
        JsonInclude.Value optIncl =
                JsonInclude.Value.construct(JsonInclude.Include.NON_ABSENT, JsonInclude.Include.USE_DEFAULTS);
        mapper.configOverride(Optional.class).setInclude(optIncl);
        mapper.configOverride(OptionalInt.class).setInclude(optIncl);
        mapper.configOverride(OptionalLong.class).setInclude(optIncl);
        mapper.configOverride(OptionalDouble.class).setInclude(optIncl);
        mapper.enable(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE);
        mapper.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        mapper.setSerializationInclusion(JsonInclude.Include.NON_NULL);
        return mapper;
    }

    /**
     * Applies the broadly-safe {@code vertique} defaults to {@code mapper} and returns the same
     * instance (mutates and returns) — exactly {@link #applySystem(ObjectMapper)} followed by
     * {@link #applyOpinionated(ObjectMapper)}.
     *
     * <p>This method does <strong>not</strong> change {@link java.math.BigDecimal} serialization (stays
     * a JSON number — stock Jackson behavior) or {@link String} coercion. Callers wishing string-form
     * {@code BigDecimal} or strict-string deserialization should register the opt-in serdes separately.
     *
     * <p>The empty-optional omission contract is narrowed to bean/record properties; see the class
     * javadoc for the exact boundaries (root values, collection elements, map values, mutable-POJO
     * binding, and per-property {@code @JsonInclude} precedence).
     *
     * @param mapper the {@link ObjectMapper} to configure; must not be {@code null}
     * @return the same {@code mapper} instance, now configured with the {@code vertique} defaults
     * @see #applySystem(ObjectMapper)
     * @see #applyOpinionated(ObjectMapper)
     * @see BigDecimalAsStringSerializer
     * @see BigDecimalStrictStringDeserializer
     * @see StrictStringDeserializer
     */
    public static ObjectMapper apply(ObjectMapper mapper) {
        return applyOpinionated(applySystem(mapper));
    }
}
