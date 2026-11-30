// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.KeyDeserializer;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.module.SimpleModule;
import dev.vertique.core.json.JsonProfileId;
import jakarta.annotation.Nullable;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;

/**
 * Built-in {@code vertique-strict} profile: the {@code vertique} opinionated defaults plus strict input rules and
 * exact, bounded decimal numbers.
 *
 * <p>This is the third reserved built-in profile: it is always registered by the framework alongside
 * the {@code system} and {@code vertique} profiles, under the reserved id {@code vertique-strict}.
 * Like the {@code vertique} profile it owns its own {@link ObjectMapper} — built once from
 * {@link JacksonDefaults#apply(ObjectMapper)} — so it never mutates Vert.x's shared
 * {@code DatabindCodec.mapper()}.
 *
 * <p><strong>Exact decimals as plain JSON numbers.</strong> {@code USE_BIG_DECIMAL_FOR_FLOATS} stays enabled (the
 * {@code vertique} defaults enable it) and {@link JsonNodeFeature#STRIP_TRAILING_BIGDECIMAL_ZEROES} is disabled, so
 * a decimal binds as an exact {@link BigDecimal} with the scale of its text in typed, untyped ({@code Object},
 * {@code Map<String, Object>}, {@code JsonObject}) and tree targets alike, and is written back as a plain JSON
 * number, never scientific notation:
 *
 * <ul>
 *   <li>{@link BigDecimalPlainNumberSerializer} writes a typed {@link BigDecimal} as a plain number;
 *   <li>{@link BoundedBigDecimalDeserializer} reads a typed {@link BigDecimal} from a JSON number only — a JSON
 *       string raises a {@link com.fasterxml.jackson.databind.exc.MismatchedInputException};
 *   <li>{@link StrictDecimalDeserializers} chooses a bounded deserializer for every target that can hold a decimal,
 *       by what the target can hold: {@code BigDecimal}, {@code BigInteger}, {@code Number}, {@code Object},
 *       {@code Serializable}, {@code Comparable}, the JSON tree types, {@code JsonObject} and {@code JsonArray}, also
 *       inside an {@code Optional}, an array, a collection or a map;
 *   <li>the generator writes {@link BigDecimal} values in plain form, so tree nodes are plain too.
 * </ul>
 *
 * <p>Both serdes are type-level: a property carrying {@link DecimalString} wins over them by Jackson's
 * property-over-type precedence and keeps the bounded string form.
 *
 * <p><strong>One decimal bound: 1,000</strong> ({@link DecimalBound}). On read, the factory keeps the operator's
 * {@code StreamReadConstraints} with {@code maxNumberLength} lowered to at most 1,000, and every decimal a strict
 * deserializer produces must have a scale magnitude of at most 1,000; the untyped, tree and Vert.x deserializers walk
 * their result iteratively. On write, a {@link BigDecimal} whose scale magnitude exceeds 1,000, or whose plain form
 * would exceed 1,000 characters, is refused before its plain form is built. Rejection messages name only the bound.
 *
 * <p><strong>No coercion into {@code String}.</strong> {@link StrictStringDeserializer} makes a {@link String}
 * property reject a JSON number or boolean instead of silently becoming {@code "42"} / {@code "true"}.
 *
 * <p><strong>A JSON value binds only to a target of its own JSON type.</strong> Scalar coercion is disabled
 * ({@link MapperFeature#ALLOW_COERCION_OF_SCALARS}) and a number no longer binds into an enum
 * ({@link DeserializationFeature#FAIL_ON_NUMBERS_FOR_ENUMS}). {@link StrictScalarDeserializers} reads integer
 * positions exactly ({@code 1.0} binds, {@code 1.5} and an out-of-range value are refused), booleans from
 * {@code true}/{@code false} only, characters from a one-character string only, refuses an explicit {@code null}
 * into a primitive while an omitted primitive keeps its default, and refuses a number or boolean into a date-time
 * target. Every primitive array refuses a {@code null} element. A property carrying {@link DecimalString} keeps
 * reading a JSON string. Every refusal names the token kind and the target type, never the value.
 *
 * <p><strong>Finite numbers only, both ways.</strong> {@link FiniteFloatingPointSerdes} reads floating-point targets
 * from finite JSON numbers only (the strings {@code "NaN"} and {@code "Infinity"}, and {@code 1e400} into a
 * {@code double}, are refused); the tree, untyped and Vert.x reads refuse a non-finite node. The factory's
 * {@link FiniteGeneratorDecorator} refuses to write a non-finite {@code double} or {@code float} from any position,
 * and a {@link BigDecimal} beyond the decimal write bound, such as a tree's decimal node.
 *
 * <p><strong>{@code BigDecimal} map keys are bounded.</strong> A {@code Map<BigDecimal, ?>} key is parsed by the
 * nested {@link BigDecimalKeyDeserializer}, which enforces the bounded plain-decimal grammar of
 * {@link BigDecimalStrictStringDeserializer#parseBounded(String)}, so a JSON object key cannot smuggle an
 * exponent-notation literal (e.g. {@code "1e-2000000000"}) into an amplification-prone {@code BigDecimal}. The nested
 * {@link BigDecimalKeySerializer} writes a key through the same bounded plain form
 * ({@link BigDecimalAsStringSerializer#boundedPlainString(BigDecimal)}) rather than Jackson's default
 * {@link BigDecimal#toString()}, which uses scientific notation for a small-scale value ({@code "0.0000001"} →
 * {@code "1E-7"}) — a form the key deserializer would reject, so the profile could not read back its own output.
 *
 * <p><strong>A repeated identical key is a parse error.</strong> This profile's mapper enables
 * {@link JsonParser.Feature#STRICT_DUPLICATE_DETECTION}; the {@code vertique} and {@code system}
 * mappers are unchanged and keep the last value. Because a REST route parses raw body bytes with its
 * effective profile's mapper, a route under {@code vertique-strict} answers 400 to a body repeating a
 * key before the resource runs — except where that mapper is also the installed process codec, in
 * which case the binder swallows the parse rejection and binds the raw buffer, and only a synthesized
 * body schema under {@code web-validation} still produces the 400. An application selecting this
 * profile as {@code json.systemProfile} installs the same mapper as the process JSON codec, so the
 * codec's delegated decode methods reject a repeated key too, while its streaming overloads and the
 * static {@code DatabindCodec} parser helpers keep accepting it, as that codec's own contract
 * documents. The MCP envelope codec already rejects a repeated key under every profile.
 *
 * <p>The same feature is the signal the schema generator reads to decide how it describes several
 * {@code @JsonAlias} spellings of one property: under this profile they are published as mutually
 * exclusive, so a body carrying a property under two spellings is rejected at the gate, while the
 * binder itself accepts it under every profile. No separate flag or configuration key decides that.
 *
 * <p><strong>No schema override.</strong> The profile declares no JSON Schema type override: a {@code BigDecimal}
 * is published as a number, as under the other built-in profiles.
 *
 * <p>This type is package-private, is seeded separately from application-contributed profiles, and
 * is run through the registry's structural round-trip probe like every other mapper; the probe
 * payload carries no null-valued field and no {@link BigDecimal}, so the inherited {@code NON_NULL}
 * inclusion does not affect it. Applications must not contribute a profile with the reserved
 * {@code vertique-strict} id.
 *
 * @see VertiqueJsonProfileCodec
 * @see JacksonDefaults
 */
final class VertiqueStrictJsonProfileCodec extends Jackson2JsonProfileCodec {

    /** The reserved id this built-in profile registers under. */
    static final JsonProfileId ID = JsonProfileId.of("vertique-strict");

    /** The primitive array classes whose {@code null} elements are refused. */
    private static final List<Class<?>> PRIMITIVE_ARRAYS = List.of(
            boolean[].class,
            byte[].class,
            char[].class,
            short[].class,
            int[].class,
            long[].class,
            float[].class,
            double[].class);

    /**
     * The single independent {@link ObjectMapper} backing this profile, built once at construction.
     * It is never the shared Vert.x {@code DatabindCodec.mapper()}.
     */
    private final ObjectMapper mapper = buildMapper(null);

    /**
     * Builds this profile's mapper: the {@code vertique} defaults, then the strict overlay.
     *
     * <p>Order matters. {@link JacksonDefaults#apply(ObjectMapper)} runs first (it re-registers
     * Vert.x's Jackson module last so Vert.x's {@code Instant} serializer stays authoritative), then
     * the strict features and read limit are set, and finally the strict serdes are registered as one
     * {@code vertique-strict} module, last — a later module wins over the serializers and deserializers
     * registered before it, including Vert.x's {@code JsonObject} and {@code JsonArray} deserializers.
     *
     * @param limits the read limits to apply in place of the inherited operator limits, or {@code null} to keep the
     *     inherited ones (the numeric token length is lowered to the decimal bound either way)
     * @return a freshly configured, profile-owned {@link ObjectMapper}
     */
    static ObjectMapper buildMapper(@Nullable JsonReadLimits limits) {
        // Every generator of this mapper refuses non-finite numbers and oversized decimals, from any position.
        JsonFactory factory = JsonFactory.builder()
                .addDecorator(new FiniteGeneratorDecorator())
                .build();
        ObjectMapper m = JacksonDefaults.apply(new ObjectMapper(factory));
        // Trees keep a decimal's scale, as typed and untyped targets do.
        m.configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false);
        // Tree nodes write their BigDecimal through the generator directly; write it in plain form there too.
        m.enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN.mappedFeature());
        // A repeated identical key is a parse error under this profile, where every other built-in
        // mapper keeps the last value. It is also the signal the schema generator reads to decide that several
        // @JsonAlias spellings of one property are published as mutually exclusive, so the profile's
        // schema rule and its parser agree by construction rather than through a second flag.
        m.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        // Keep the operator's read limits, with the numeric token length lowered to the decimal bound.
        StreamReadConstraints inherited = m.getFactory().streamReadConstraints();
        StreamReadConstraints.Builder constraints = inherited.rebuild();
        if (limits != null) {
            constraints
                    .maxNestingDepth(limits.maxNestingDepth())
                    .maxNumberLength(limits.maxNumberLength())
                    .maxStringLength(limits.maxStringLength())
                    .maxNameLength(limits.maxNameLength())
                    .maxDocumentLength(limits.maxDocumentLength())
                    .maxTokenCount(limits.maxTokenCount());
        }
        StreamReadConstraints applied = constraints.build();
        m.getFactory()
                .setStreamReadConstraints(constraints
                        .maxNumberLength(DecimalBound.maxNumberLength(applied.getMaxNumberLength()))
                        .build());
        // A JSON value binds only to a target of its own JSON type.
        m.configure(MapperFeature.ALLOW_COERCION_OF_SCALARS, false);
        m.enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        // A null element of a primitive array is refused, not read as zero.
        for (Class<?> array : PRIMITIVE_ARRAYS) {
            m.configOverride(array).setSetterInfo(JsonSetter.Value.forContentNulls(Nulls.FAIL));
        }
        m.registerModule(new StrictModule());
        return m;
    }

    /**
     * The single {@code vertique-strict} Jackson module: the plain-number {@code BigDecimal} serializer, the strict
     * {@code String} deserializer, the bounded {@code BigDecimal} key serdes, the {@link StrictDecimalDeserializers},
     * {@link StrictScalarDeserializers} and {@link FiniteFloatingPointSerdes} hooks, and the modifier wrapping the
     * date-time and enum deserializers.
     */
    private static final class StrictModule extends SimpleModule {

        private static final long serialVersionUID = 1L;

        StrictModule() {
            super("vertique-strict");
            addSerializer(BigDecimal.class, new BigDecimalPlainNumberSerializer());
            addDeserializer(String.class, new StrictStringDeserializer());
            addDeserializer(CharSequence.class, new StrictStringDeserializer());
            addKeySerializer(BigDecimal.class, new BigDecimalKeySerializer());
            addKeyDeserializer(BigDecimal.class, new BigDecimalKeyDeserializer());
        }

        @Override
        public void setupModule(SetupContext context) {
            super.setupModule(context);
            // Added after the simple deserializers, so these hooks are consulted first; their target types are
            // disjoint.
            context.addDeserializers(new FiniteFloatingPointSerdes());
            context.addDeserializers(new StrictScalarDeserializers());
            context.addDeserializers(new StrictDecimalDeserializers());
            context.addBeanDeserializerModifier(StrictScalarDeserializers.modifier());
        }
    }

    // --- BigDecimal map-key bound ---

    /**
     * Bounded {@code BigDecimal} key {@link JsonSerializer} for {@code Map<BigDecimal, ?>} keys under
     * the {@code vertique-strict} profile.
     *
     * <p>Delegates to the shared {@link BigDecimalAsStringSerializer#boundedPlainString(BigDecimal)}
     * helper — the same write-side length bound a {@code BigDecimal} <em>value</em> is held to —
     * writing the key via {@link JsonGenerator#writeFieldName(String)} rather than
     * {@link JsonGenerator#writeString(String)}. Without this, Jackson's default key serializer for
     * {@link BigDecimal} writes {@link BigDecimal#toString()}, which uses scientific notation for a
     * small-scale value; {@link BigDecimalKeyDeserializer} would then reject that form on read, so the
     * profile could not read back its own output. The bound must be enforced here too: switching keys
     * to the unbounded {@code toPlainString()} would newly expose the egress amplification the
     * value-side bound already prevents, since {@code toString()} stays compact for a huge-scale value
     * where {@code toPlainString()} would not.
     *
     * <p>A rejection is surfaced via {@link JsonMappingException#from(JsonGenerator, String)}, the same
     * clean, checked Jackson mapping exception the value-side serializer uses. The message this class
     * produces is value-free: it names only the bound and the offending scale/precision/length, never
     * the key's digits. Jackson then appends its own reference chain — {@code MapSerializer} catches
     * the throw and calls {@code wrapAndThrow(provider, e, value, String.valueOf(keyElem))} under the
     * default {@link com.fasterxml.jackson.databind.SerializationFeature#WRAP_EXCEPTIONS} — so the
     * final {@link JsonMappingException#getMessage()} <strong>does</strong> carry the key's
     * {@link BigDecimal#toString()} form in the {@code "(through reference chain: …)"} suffix. That
     * suffix is bounded by the key's precision, never by the plain-form expansion this bound rejects,
     * since {@code toString()} stays compact for a huge scale, and it contains only
     * {@code [0-9.\-E+]} characters, so no control characters can ride along. The value-side serializer
     * has no such exposure: there the chain names the enclosing property, not the rejected value.
     */
    private static final class BigDecimalKeySerializer extends JsonSerializer<BigDecimal> {

        /**
         * Writes {@code value} as a bounded plain-decimal JSON object field name.
         *
         * @param value      the {@link BigDecimal} map key to write; never {@code null}
         * @param gen        the {@link JsonGenerator} to write into
         * @param serializers the active {@link SerializerProvider} (unused)
         * @throws IOException if the underlying generator throws, or {@code value}'s plain-string form
         *     would exceed {@value BigDecimalStrictStringDeserializer#MAX_LENGTH} characters; the
         *     message names the bound and the offending scale/precision/length; Jackson's reference
         *     chain, appended downstream, additionally carries the key's {@code toString()} form — see
         *     the class javadoc
         */
        @Override
        public void serialize(BigDecimal value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            try {
                gen.writeFieldName(BigDecimalAsStringSerializer.boundedPlainString(value));
            } catch (IllegalArgumentException rejected) {
                throw JsonMappingException.from(gen, rejected.getMessage());
            }
        }
    }

    /**
     * Bounded {@link KeyDeserializer} for {@code Map<BigDecimal, ?>} keys under the
     * {@code vertique-strict} profile.
     *
     * <p>Delegates to the shared {@link BigDecimalStrictStringDeserializer#parseBounded(String)}
     * helper, so a map key is held to the exact same bounded plain-decimal grammar
     * ({@code -?[0-9]+(\.[0-9]+)?}, at most {@value BigDecimalStrictStringDeserializer#MAX_LENGTH}
     * characters) as a {@code BigDecimal} value — a JSON object key cannot bypass the value-side
     * grammar bound and smuggle an exponent-notation literal into an amplification-prone
     * {@code BigDecimal}.
     *
     * <p>A rejection is surfaced via {@link JsonMappingException#from(DeserializationContext, String)},
     * the same clean, checked Jackson mapping exception the deserializer's grammar-mismatch branch
     * uses — never a raw {@link NumberFormatException} or an unchecked type that would surface as an
     * uncaught server error. The message never echoes the rejected key text (log-injection hygiene).
     */
    private static final class BigDecimalKeyDeserializer extends KeyDeserializer {

        /**
         * Parses {@code key} as a bounded plain-decimal {@link BigDecimal}.
         *
         * @param key  the JSON object's raw key text
         * @param ctxt the active deserialization context, used only for clean error reporting
         * @return the parsed {@link BigDecimal}
         * @throws IOException if {@code key} violates the bounded plain-decimal grammar; the message
         *     names the bound and the rejected key's length, never the key text itself
         */
        @Override
        public Object deserializeKey(String key, DeserializationContext ctxt) throws IOException {
            try {
                return BigDecimalStrictStringDeserializer.parseBounded(key);
            } catch (IllegalArgumentException rejected) {
                throw JsonMappingException.from(ctxt, rejected.getMessage());
            }
        }
    }

    /**
     * {@inheritDoc}
     *
     * @return the reserved {@code vertique-strict} id
     */
    @Override
    public JsonProfileId id() {
        return ID;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Returns the single independent {@link ObjectMapper} this profile owns — built once from the
     * {@code vertique} defaults plus the strict overlay and returned as-is, never copied or wrapped.
     * This mapper is the profile's own instance, so the {@code vertique-strict} profile never mutates
     * Vert.x's shared {@code DatabindCodec.mapper()}.
     *
     * @return the {@link ObjectMapper} backing the {@code vertique-strict} profile
     */
    @Override
    protected ObjectMapper mapper() {
        return mapper;
    }
}
