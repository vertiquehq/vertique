// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json.schema;

import com.fasterxml.classmate.ResolvedType;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.AnnotationIntrospector;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.introspect.AnnotatedMember;
import com.fasterxml.jackson.databind.introspect.AnnotatedParameter;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.type.TypeFactory;
import com.github.victools.jsonschema.generator.CustomDefinition;
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2;
import com.github.victools.jsonschema.generator.CustomPropertyDefinition;
import com.github.victools.jsonschema.generator.CustomPropertyDefinitionProvider;
import com.github.victools.jsonschema.generator.FieldScope;
import com.github.victools.jsonschema.generator.MemberScope;
import com.github.victools.jsonschema.generator.MethodScope;
import com.github.victools.jsonschema.generator.OptionPreset;
import com.github.victools.jsonschema.generator.SchemaGenerationContext;
import com.github.victools.jsonschema.generator.SchemaGenerator;
import com.github.victools.jsonschema.generator.SchemaGeneratorConfig;
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder;
import com.github.victools.jsonschema.generator.SchemaVersion;
import com.github.victools.jsonschema.module.jackson.JacksonModule;
import com.github.victools.jsonschema.module.jakarta.validation.JakartaValidationModule;
import com.github.victools.jsonschema.module.jakarta.validation.JakartaValidationOption;
import com.github.victools.jsonschema.module.swagger2.Swagger2Module;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonSchemaTypeOverride.Direction;
import jakarta.validation.Validator;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * INTERNAL framework seam — callable by sibling Vertique modules only; not an application contract and outside the application maturity promise.
 *
 * Generates deterministic, canonical Draft 2020-12 JSON Schema documents from a resolved Java
 * {@link Type} using Victools, configured with the Jackson, Jakarta Validation, and Swagger 2
 * annotation modules.
 *
 * <p>An instance is constructed through exactly one of three static factories, each selecting how
 * Victools discovers Jackson properties and which profile-declared schema-type overrides apply:
 *
 * <ul>
 *   <li>{@link #withVictoolsDefaults()} — the current REST-compatible mode. Victools is
 *       constructed without a supplied {@code ObjectMapper}, using its own default mapper. No
 *       profile schema-type override is applied.
 *   <li>{@link #forInputProfile(JsonProfileCodec)} — Victools property discovery is driven by
 *       {@code profile.unwrap(ObjectMapper.class)}, and only the profile's {@code INPUT}- and {@code BOTH}-direction
 *       {@code JsonSchemaTypeOverride} declarations apply.
 *   <li>{@link #forOutputProfile(JsonProfileCodec)} — the output-direction counterpart: Victools
 *       property discovery is driven by {@code profile.unwrap(ObjectMapper.class)}, and only the profile's {@code
 *       OUTPUT}- and {@code BOTH}-direction overrides apply.
 * </ul>
 *
 * <p>All three modes install the same Victools modules and options: the Jackson module, the
 * Jakarta Validation module with {@code NOT_NULLABLE_FIELD_IS_REQUIRED} and {@code
 * INCLUDE_PATTERN_EXPRESSIONS}, and the Swagger 2 module. Only the mapper source and the selected
 * profile overrides differ between modes.
 *
 * <p><strong>Which properties the input direction describes.</strong>
 * {@link #forInputProfile(JsonProfileCodec)} describes a property when the profile mapper's own
 * resolved bean deserializer reports it bound — a field, a setter, a creator parameter or a builder
 * method — and never through a walk of the Java source's fields. Jackson populates a private field
 * through reflection wherever the mapper infers property mutators — its default, and the setting
 * every built-in profile leaves alone — so a getter-only property with a field behind it is bound and
 * is described; a mapper that disables that inference does not bind a private field that has no setter,
 * so such a scalar property is not described. A builder type is filled
 * through its builder rather than through the field: a builder method's own constraint is borrowed
 * from the built type's Jackson-introspected property of the same wire name — unconditionally, for
 * any builder, when that property has a getter and a backing field; only when it has no getter does
 * the borrow require {@link BuilderBorrowDetector} to judge it sound (a Lombok {@code @Builder
 * @Jacksonized} type, or the exact shape it generates). A property Jackson's introspection reports no
 * accessor for at all — a Lombok {@code @Builder} type's constrained private field with no {@code
 * @Getter} — still
 * publishes by type, with no borrowed constraint, since the floor has nothing to join it by; a {@link
 * jakarta.validation.Validator} supplement, when one is active, still renders the constraint for that
 * one property by its own field-name join, independent of the floor's own borrow. The backing storage
 * of an any-setter or an any-getter is never described as a named property, and
 * it is identified by member alone — a field annotated {@code @JsonAnySetter}, the record component
 * whose field that is, a field annotated {@code @JsonAnyGetter}, and the field a method
 * {@code @JsonAnyGetter} returns — so a real property is never hidden because its name matches one an
 * accessor method implies. For a type Jackson deserializes as map-like or collection-like the
 * any-setter is ignored, as Jackson ignores it. A property marked {@code @JsonIgnore} or read-only
 * stays absent, and a write-only property is described with {@code writeOnly}. The output direction
 * is unaffected by this rule: {@link #forOutputProfile(JsonProfileCodec)} describes a property
 * Jackson reports serializable whose access is not {@code WRITE_ONLY}.
 *
 * <p><strong>How the input direction describes an any-setter's extra keys.</strong> A type with an
 * any-setter — other than one Jackson deserializes as map-like or collection-like, where Jackson
 * ignores the any-setter and so does this generator — describes its extra keys through {@code
 * additionalProperties}: the map value type of a field-level any-setter, or the second parameter of
 * a method-level one, published as this generator's own definition of that type, so profile
 * overrides, formats, and shared definitions apply to an extra value exactly as they do to a named
 * property. An unconstrained value type — {@code Object}, {@code JsonNode}, {@code TreeNode}, or a
 * wildcard or raw form resolving to one — is the empty schema, which accepts every JSON value. A
 * class-level {@code @Schema(additionalProperties = FALSE)}, declared or inherited, keeps the object
 * closed; a class-level {@code @Schema(additionalProperties = TRUE)} says less than the typed
 * description, which therefore wins.
 *
 * <p>Where extra keys are described, one reserved set is refused under {@code propertyNames},
 * computed as a difference rather than as a list of categories: every name Jackson
 * binds on input for that type, minus every name the document publishes under {@code properties},
 * minus every name whose Jackson property definition carries no member at all. Without it, a name
 * the document never published — a name marked {@code @JsonIgnore} or read-only, a class-level
 * ignoral, a method {@code @JsonAnyGetter}'s storage field, or a name bound only through a setter,
 * an accessor pair, a {@code @Schema(hidden = true)} field, or a {@code transient} field — would be
 * accepted as an ordinary extra key and bound straight into the member it names. The subtraction of
 * published names is by member, never by spelling, so a property published under some other name is
 * not reserved; the subtraction of memberless definitions fails open for the one shape whose member
 * identity cannot be recovered, a creator parameter renamed away from its field, which therefore
 * keeps accepting the traffic it already accepted. A field that is both {@code @JsonAnyGetter} and
 * {@code @JsonAnySetter} reserves no storage name, because Jackson stores a key with that name as an
 * ordinary entry of the map.
 *
 * <p>A case-sensitively bound type refuses its reserved set with {@code propertyNames: {"not":
 * {"enum": [...]}}}, the names sorted. A case-insensitively bound type always carries a {@code
 * propertyNames} refusing any key that contains a non-ASCII code unit, {@code {"not": {"pattern":
 * "[^\\x00-\\x7F]"}}}, whether or not its extra keys are described, because such a key can fold onto
 * a bound name; when it also reserves a name, the reserved set is refused in an assertion of its own,
 * by one anchored pattern of the names' ASCII case folds, and the two refusals are the two entries of
 * one {@code allOf}, the non-ASCII refusal first: {@code {"allOf": [{"not": {"pattern":
 * "[^\\x00-\\x7F]"}}, {"not": {"pattern": "^(?:<folds>)(?![\\s\\S])"}}]}}. Any other {@code
 * propertyNames} in a document comes only from a profile override fragment, which replaces the whole
 * description of its class: it is published as declared, and is never guarded or listed.
 *
 * <p><strong>The redaction manifest.</strong> A reserved-name assertion spells the reserved names
 * out, so {@link #describe(Type)} binds every document to a {@link RedactionManifest}: the sorted RFC
 * 6901 pointers of every reserved-name assertion in the finished document — the case-sensitive rule
 * itself, or the case-insensitive rule's second {@code allOf} entry — including every copy alias
 * expansion or case-fold publication makes of it, and the digest of the document's canonical bytes.
 * Removing exactly the listed pointers leaves no reserved name in any spelling or fold, while the
 * non-ASCII refusal remains. The generator marks each assertion with a generator-private keyword
 * where it emits it; after every other post-generation pass and before canonicalization, one final
 * pass over the document's schema positions lists every marked position and removes the keyword, in
 * every construction mode, so no generated document carries it. A profile override fragment carrying
 * that keyword on a schema object is refused when the generator is constructed, as one carrying the
 * alias-expansion keyword is.
 *
 * <p><strong>Output renames.</strong> The output direction publishes each member under the name the
 * schema library resolves for it, so a {@code @Schema(name = ...)} can publish a member under a name
 * other than the one the profile's mapper serializes it under. {@link #outputRenames(Type)} reports
 * every such member reachable from a type without changing the document; only a generator built by
 * {@link #forOutputProfile(JsonProfileCodec)} answers it.
 *
 * <p><strong>Hidden members.</strong> Neither direction honors {@code
 * io.swagger.v3.oas.annotations.Hidden}, and each honors {@code @Schema(hidden = true)} only at some
 * positions: a member or type carrying a hiding marker the generator ignores stays in the document, so
 * the input direction keeps validating it and the output direction keeps publishing it. {@link
 * #hiddenMembers(Type)} reports every member and type the document describes that carries either
 * marker, without changing the document; a generator built by either {@code forInputProfile} overload
 * or by {@link #forOutputProfile(JsonProfileCodec)} answers it for its own direction.
 *
 * <p><strong>How the input direction describes an alias spelling.</strong> Every {@code @JsonAlias}
 * spelling Jackson reports for a visible input property that does not back an any-accessor is listed
 * under {@code properties} with a deep copy of the schema that property is published with, so the
 * same constraints apply under either spelling instead of the alias passing a gate undescribed. A
 * spelling that is already another property's name — the type's own name for it, whether or not the
 * document publishes that property — is not listed. A spelling more than one property of the type
 * claims is listed with the claimant Jackson's own deserializer routes it to, the property the
 * spelling actually binds into, and where extras are described nothing is reserved for it.
 * Listing runs over the finished document, after generation, so every reference a copied schema
 * carries is already resolved; it copies the owning property's own entry in the finished {@code
 * properties} object and does nothing when that entry is absent, so a spelling is listed exactly
 * where its property's own wire name is published and stays reserved everywhere else.
 *
 * <p>A required aliased property leaves the top-level {@code required} list, because one rule per
 * aliased property states which spellings may appear instead. Under a lenient profile a required
 * property needs at least one spelling ({@code anyOf} of {@code {"required": [spelling]}}) and an
 * optional one needs no rule; under a strict profile a required property needs exactly one ({@code
 * oneOf} of the same branches) and an optional one at most one (the same branches plus a {@code
 * {"not": {"anyOf": [...]}}} branch for none present). The rules are appended to one {@code allOf},
 * or stand alone when there is one rule and its keyword is free, and their branches carry only {@code
 * required} or {@code not}, never {@code properties}. A profile is strict exactly when its own
 * mapper — the one the binder parses with — enables {@code
 * JsonParser.Feature.STRICT_DUPLICATE_DETECTION}; no flag, SPI member, or configuration key decides
 * it. The binder itself accepts several spellings under every profile, so the one-spelling rule is
 * the schema's alone.
 *
 * <p>The expansion plan is carried in the document under one generator-private keyword, {@link
 * AliasExpansion#MARKER}, which expansion removes; generation is therefore refused, with a bounded
 * diagnostic naming the type and that name, for a type publishing a property whose wire name equals
 * it — including a property expansion would publish under it for an alias spelling — in every
 * construction mode.
 *
 * <p>A profile's declared {@code JsonSchemaTypeOverride}s narrow how the generator represents an
 * exact Java class: the override fragment defines the baseline wire contract for that class, and
 * property-level Swagger schema metadata or applicable Jakarta constraints may further narrow —
 * never replace or broaden — that baseline. Where both the profile and a property contribute the
 * same single-valued keyword, generation represents their conjunction explicitly rather than
 * relying on registration or keyword-merge order; a detectable structural conflict fails
 * generation with {@link JsonSchemaGenerationException} instead of producing an unsatisfiable
 * contract. A non-default {@code implementation = ...} redirect on a property whose declared type
 * graph carries an effective override also fails generation, because the pinned Victools version
 * silently drops the override fragment once {@code implementation} redirects the member's
 * resolved type. Every form the Swagger module reads that redirect from is covered — a direct
 * {@code @Schema}, {@code @ArraySchema(schema = ...)}, and {@code @ArraySchema(arraySchema = ...)} —
 * and the declared type is resolved against its declaring context, so a member inherited from a
 * generic supertype is checked against the class the subtype binds it to.
 *
 * <p>A Jakarta constraint still targets the <em>materialized Java value</em>: a numeric-domain
 * keyword ({@code minimum}, {@code maximum}, {@code exclusiveMinimum}, {@code exclusiveMaximum}) that
 * an override's effective wire type can no longer satisfy — for example {@code @DecimalMin} on a
 * {@code BigDecimal} an override republishes as a string — is suppressed from the published document
 * by {@link NumericDomainKeywordFilter} rather than advertised against a type it cannot apply to; Bean
 * Validation still enforces it against the Java value.
 *
 * <p>{@code forInputProfile(null)} and {@code forOutputProfile(null)} throw {@link
 * NullPointerException} naming {@code "profile"}. A null profile id, mapper, override list,
 * override, or override member fails construction with a bounded {@link
 * JsonSchemaGenerationException} that names only the profile id when one is available. Validation
 * of the profile's override declarations is whole-declaration: the full list is expanded to
 * {@code (class, INPUT)} / {@code (class, OUTPUT)} keys and checked for duplicates before
 * direction filtering, so a profile carrying any duplicate effective mapping is rejected by both
 * factories regardless of which direction the conflict affects.
 *
 * <p>The generator never mutates the supplied profile, mapper, override list, or fragments; the
 * caller must finish profile and mapper construction before generator construction and must not
 * mutate the mapper afterward.
 *
 * <p>Calls on one instance are safe from multiple threads: the complete generation and
 * canonicalization operation is serialized per instance through an instance-local lock. Different
 * instances share no lock and may generate concurrently. This class exposes no Victools type in
 * its public signature.
 *
 * <p>A failed call leaves the instance fully reusable. Any abnormal exit from the underlying
 * generator restores the per-generation provider state that generator resets on its own success
 * path, so a rejected type never changes what a later call on the same instance publishes — see
 * {@link #restoreProviderStateAfterAbortedGeneration(Throwable)}.
 */
public final class AnnotationJsonSchemaGenerator {

    /**
     * The one dialect this class generates for. Both public factories pin it, and the package-private
     * injection seam enforces it: the post-generation walks' subschema-position allowlist names this
     * dialect's keywords, and Victools renames several of them under an older dialect.
     */
    private static final SchemaVersion REQUIRED_SCHEMA_VERSION = SchemaVersion.DRAFT_2020_12;

    /** The configured Victools generator; its configuration is fixed at construction. */
    private final SchemaGenerator generator;

    /** The input direction's property source, or {@code null} in the other construction modes. */
    private final InputPropertyDescriber describer;

    /**
     * The output direction's property-name resolver, or {@code null} in the other construction modes.
     * It is present exactly when the instance was built by {@link #forOutputProfile(JsonProfileCodec)},
     * the only kind {@link #outputRenames(Type)} answers for.
     */
    private final OutputPropertyNameResolver outputNames;

    /**
     * The recorder of described members and types that carry {@code @Hidden}, {@code @Schema(hidden =
     * true)}, or both, or {@code null} in the victools-defaults and injected-generator modes. It is
     * present exactly when the instance was built by {@link #forInputProfile(JsonProfileCodec)}, {@link
     * #forInputProfile(JsonProfileCodec, Validator)}, or {@link #forOutputProfile(JsonProfileCodec)},
     * the kinds {@link #hiddenMembers(Type)} answers for.
     */
    private final HiddenMemberRecorder hiddenMembers;

    /**
     * Whether {@link NumericDomainKeywordFilter} runs on every generated document from this instance.
     *
     * <p>{@code true} only for a profile-aware generator ({@link #forInputProfile(JsonProfileCodec)}
     * / {@link #forOutputProfile(JsonProfileCodec)}) whose profile declares at least one applicable
     * schema-type override — the only case in which a member's declared numeric Java type can end up
     * with a non-numeric effective wire type (wire-honesty). {@code
     * withVictoolsDefaults()} never substitutes a wire type for a Java type, so this is always {@code
     * false} for that mode.
     */
    private final boolean suppressInapplicableNumericKeywords;

    /**
     * The instance-local lock serializing the complete generate-and-canonicalize operation. It is a
     * plain private object so no caller can participate in — or deadlock against — this instance's
     * lock, and it is never shared between instances.
     */
    private final Object lock = new Object();

    /**
     * Wraps an already-configured Victools generator, applying no numeric-domain keyword suppression.
     *
     * <p>Package-private on purpose: it is the seam a same-package test uses to inject an
     * instrumented {@link SchemaGenerator} subclass — for instance one that blocks inside {@code
     * generateSchema} — so the per-instance serialization contract can be proven without exposing a
     * Victools type on the public surface. Application code constructs generators exclusively
     * through {@link #withVictoolsDefaults()}, {@link #forInputProfile(JsonProfileCodec)}, and
     * {@link #forOutputProfile(JsonProfileCodec)}, all of which delegate here or to the two-argument
     * constructor.
     *
     * @param generator the configured Victools generator this instance owns for its lifetime; must be
     *                  configured for {@code DRAFT_2020_12}
     * @throws NullPointerException          if {@code generator} is {@code null}
     * @throws JsonSchemaGenerationException if {@code generator} is configured for any dialect other
     *                                        than {@code DRAFT_2020_12}
     */
    AnnotationJsonSchemaGenerator(SchemaGenerator generator) {
        this(generator, false, null, null, null);
    }

    /**
     * Wraps an already-configured Victools generator, optionally applying
     * {@link NumericDomainKeywordFilter} to every document this instance generates.
     *
     * <p>The supplied generator must be configured for {@code DRAFT_2020_12}. This is the seam where
     * that premise is enforced: the public factories pin the dialect themselves, but an injected
     * generator is arbitrary, and the post-generation walks are only correct for the pinned dialect.
     *
     * @param generator                           the configured Victools generator this instance owns
     *                                             for its lifetime
     * @param suppressInapplicableNumericKeywords  whether to run {@link NumericDomainKeywordFilter}
     *                                             after generation and before canonicalization
     * @throws NullPointerException          if {@code generator} is {@code null}
     * @throws JsonSchemaGenerationException if {@code generator} is configured for any dialect other
     *                                        than {@code DRAFT_2020_12}
     */
    AnnotationJsonSchemaGenerator(SchemaGenerator generator, boolean suppressInapplicableNumericKeywords) {
        this(generator, suppressInapplicableNumericKeywords, null, null, null);
    }

    private AnnotationJsonSchemaGenerator(
            SchemaGenerator generator,
            boolean suppressInapplicableNumericKeywords,
            InputPropertyDescriber describer,
            OutputPropertyNameResolver outputNames,
            HiddenMemberRecorder hiddenMembers) {
        this.generator = requirePinnedDialect(generator);
        this.suppressInapplicableNumericKeywords = suppressInapplicableNumericKeywords;
        this.describer = describer;
        this.outputNames = outputNames;
        this.hiddenMembers = hiddenMembers;
    }

    /**
     * Rejects a Victools generator configured for any dialect but {@link #REQUIRED_SCHEMA_VERSION}.
     *
     * <p>The module's two post-generation walks descend a closed allowlist of Draft 2020-12 subschema
     * positions. Victools spells two of those positions differently under an older dialect — {@code
     * $defs} becomes {@code definitions} and {@code dependentSchemas} becomes {@code dependencies},
     * neither of which the allowlist names — so under {@code DRAFT_6} or {@code DRAFT_7} the whole
     * definition graph would silently escape both walks: an unsatisfiable definition would publish,
     * and an inapplicable numeric keyword would survive. Failing construction states that constraint
     * where it can still be acted on, rather than degrading generation invisibly.
     *
     * @param generator the generator to check; must not be {@code null}
     * @return the same generator, when it is configured for the pinned dialect
     * @throws NullPointerException          if {@code generator} is {@code null}
     * @throws JsonSchemaGenerationException if the generator is configured for another dialect
     */
    private static SchemaGenerator requirePinnedDialect(SchemaGenerator generator) {
        Objects.requireNonNull(generator, "generator");
        SchemaGeneratorConfig config = generator.getConfig();
        SchemaVersion version = config == null ? null : config.getSchemaVersion();
        if (version != REQUIRED_SCHEMA_VERSION) {
            throw Diagnostics.failure(
                    "the supplied JSON Schema generator must be configured for " + REQUIRED_SCHEMA_VERSION.name()
                            + ": the post-generation subschema-position allowlist names that dialect's keywords,"
                            + " and an older dialect renames them ($defs, dependentSchemas); the supplied generator"
                            + " is configured for " + version,
                    null);
        }
        return generator;
    }

    /**
     * Constructs a generator that reproduces the current REST-compatible Victools configuration:
     * {@code SchemaGeneratorConfigBuilder(SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON)}
     * without a supplied {@code ObjectMapper}. No profile schema-type override is applied in this
     * mode.
     *
     * @return a generator configured with Victools' own default mapper
     */
    public static AnnotationJsonSchemaGenerator withVictoolsDefaults() {
        SchemaGeneratorConfigBuilder builder =
                new SchemaGeneratorConfigBuilder(SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON);
        DecimalStringProperty.register(builder);
        return new AnnotationJsonSchemaGenerator(build(builder));
    }

    /**
     * Constructs a generator whose Victools property discovery is driven by {@code
     * profile.unwrap(ObjectMapper.class)} and whose applied schema-type overrides are the profile's {@code INPUT}-
     * and {@code BOTH}-direction declarations.
     *
     * @param profile the resolved JSON mapper profile whose mapper and input-applicable overrides
     *                drive generation; must not be {@code null}
     * @return a generator configured for the profile's input direction
     * @throws NullPointerException         if {@code profile} is {@code null}
     * @throws JsonSchemaGenerationException if the profile's id, mapper, override list, or an
     *                                        override declaration is invalid, if a fragment applying
     *                                        in this direction carries the generator's reserved
     *                                        alias-expansion keyword on a schema object, or if the
     *                                        profile declares a duplicate effective override mapping
     *                                        for this direction
     */
    public static AnnotationJsonSchemaGenerator forInputProfile(JsonProfileCodec profile) {
        return forProfile(profile, Direction.INPUT, null);
    }

    /**
     * Constructs an input-direction generator exactly as {@link #forInputProfile(JsonProfileCodec)}
     * does, except that value-schema constraints are additionally read from Bean Validation metadata
     * ({@code validator.getConstraintsForClass}), whenever a non-null {@code validator} is supplied.
     *
     * <p>Bean Validation is an optional dependency: an application without a {@link Validator}
     * available passes {@code null} (or calls the single-argument overload), and generation is
     * unchanged from before this overload existed. When a validator is supplied, the schema library's
     * own Jakarta Validation module still runs unconditionally for every scoped member — it is the
     * floor every generation mode shares — and the Bean Validation metadata source only supplements
     * or, for a bounded set of shapes, corrects what it rendered; the two are never in conflict by
     * construction, never by one disabling the other — see {@code ConstraintSource} for the join
     * rules and the group filter.
     *
     * @param profile   the resolved JSON mapper profile whose mapper and input-applicable overrides
     *                  drive generation; must not be {@code null}
     * @param validator the Bean Validation validator to source constraints from, or {@code null} to
     *                  use the annotation walk
     * @return a generator configured for the profile's input direction
     * @throws NullPointerException          if {@code profile} is {@code null}
     * @throws JsonSchemaGenerationException if the profile's id, mapper, override list, or an
     *                                        override declaration is invalid, if a fragment applying
     *                                        in this direction carries the generator's reserved
     *                                        alias-expansion keyword on a schema object, or if the
     *                                        profile declares a duplicate effective override mapping
     *                                        for this direction
     */
    public static AnnotationJsonSchemaGenerator forInputProfile(JsonProfileCodec profile, Validator validator) {
        return forProfile(profile, Direction.INPUT, validator);
    }

    /**
     * Constructs a generator whose Victools property discovery is driven by {@code
     * profile.unwrap(ObjectMapper.class)} and whose applied schema-type overrides are the profile's {@code OUTPUT}-
     * and {@code BOTH}-direction declarations.
     *
     * @param profile the resolved JSON mapper profile whose mapper and output-applicable overrides
     *                drive generation; must not be {@code null}
     * @return a generator configured for the profile's output direction
     * @throws NullPointerException         if {@code profile} is {@code null}
     * @throws JsonSchemaGenerationException if the profile's id, mapper, override list, or an
     *                                        override declaration is invalid, if a fragment applying
     *                                        in this direction carries the generator's reserved
     *                                        alias-expansion keyword on a schema object, or if the
     *                                        profile declares a duplicate effective override mapping
     *                                        for this direction
     */
    public static AnnotationJsonSchemaGenerator forOutputProfile(JsonProfileCodec profile) {
        return forProfile(profile, Direction.OUTPUT, null);
    }

    /**
     * Builds a profile-aware generator for one direction: Victools property discovery is driven by
     * the profile's mapper, and the profile's declarations applying in that direction are installed
     * as an internal custom definition provider.
     *
     * @param profile   the caller-supplied profile; must not be {@code null}
     * @param direction the direction being constructed
     * @return the configured generator
     * @throws NullPointerException          if {@code profile} is {@code null}
     * @throws JsonSchemaGenerationException if the profile's declarations are invalid
     */
    private static AnnotationJsonSchemaGenerator forProfile(
            JsonProfileCodec profile, Direction direction, Validator validator) {
        Objects.requireNonNull(profile, "profile");
        ValidatedProfile validated = ValidatedProfile.forDirection(profile, direction);

        SchemaGeneratorConfigBuilder builder = new SchemaGeneratorConfigBuilder(
                validated.mapper(), SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON);
        // First of the member-scope providers: an annotated property is decided ahead of the profile override
        // provider and the @Schema(implementation) guard.
        DecimalStringProperty.register(builder);
        boolean hasOverrides = validated.hasOverrides();
        if (hasOverrides) {
            builder.forTypesInGeneral().withCustomDefinitionProvider(new ProfileOverrideDefinitionProvider(validated));
            // Registered before the annotation modules, so the guard is consulted for every member
            // regardless of what a module's own member-scope provider decides to supply.
            builder.forFields().withCustomDefinitionProvider(new SchemaImplementationGuard<FieldScope>(validated));
            builder.forMethods().withCustomDefinitionProvider(new SchemaImplementationGuard<MethodScope>(validated));
        }
        // After the override provider, so a profile's override for a wrapper still wins.
        builder.forTypesInGeneral().withCustomDefinitionProvider(new VertxJsonWrapperDefinitionProvider());
        InputPropertyDescriber describer = null;
        OutputPropertyNameResolver outputNames = null;
        HiddenMemberRecorder hiddenMembers = new HiddenMemberRecorder(validated, direction);
        // Bean Validation metadata supplements the input direction only: it is the direction
        // InputPropertyDescriber already owns the join for, and the output direction's own
        // OutputPropertyNameResolver has no equivalent join to a Validator's property descriptors. The
        // Jakarta Validation module is always installed as the floor regardless (see build() below);
        // null here means "no supplement", not "no constraints".
        ConstraintSource supplement =
                direction == Direction.INPUT && validator != null ? new MetadataConstraintSource(validator) : null;
        if (direction == Direction.INPUT) {
            // Read once, from the profile's own mapper instance: the same one that parses a body at the
            // REST gate, so the published rule and the binder's parse decision cannot disagree.
            boolean strict = validated.mapper().getFactory().isEnabled(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            describer = new InputPropertyDescriber(validated.mapper(), strict, supplement, validated, hiddenMembers);
        } else {
            outputNames = new OutputPropertyNameResolver(validated.mapper());
        }
        return new AnnotationJsonSchemaGenerator(
                build(builder, describer, outputNames, hiddenMembers),
                hasOverrides,
                describer,
                outputNames,
                hiddenMembers);
    }

    /**
     * Installs the modules and options every construction mode shares — the Jackson module, the
     * Jakarta Validation module with {@code NOT_NULLABLE_FIELD_IS_REQUIRED} and
     * {@code INCLUDE_PATTERN_EXPRESSIONS}, and the Swagger 2 module — and builds the generator.
     *
     * <p>{@code OptionPreset.PLAIN_JSON}'s own options, including {@code ALLOF_CLEANUP_AT_THE_END},
     * are deliberately left untouched in all three modes: only the mapper source and the selected
     * profile overrides differ between modes.
     *
     * @param builder the mode-specific config builder
     * @return the configured Victools generator
     */
    private static SchemaGenerator build(SchemaGeneratorConfigBuilder builder) {
        return build(builder, null, null, null);
    }

    /**
     * Installs the shared annotation modules and, for profile-aware generation, the direction's
     * property source.
     *
     * <p>The input direction describes an object from the profile mapper's resolved deserializer
     * through {@link InputPropertyDescriber}, registered as a type definition provider <em>after</em>
     * the modules: the Jackson module's subtype resolver keeps precedence for a polymorphic root and
     * consults the describer for each concrete subtype, and the profile override provider, registered
     * before the modules, keeps precedence for an overridden class. The output direction keeps the
     * schema library's own walk and only projects the mapper's serialization names and visibility onto
     * it through {@link OutputPropertyNameResolver}, because Victools' Jackson module reads annotations
     * but not an {@link ObjectMapper}-level naming strategy. The same resolver is also registered as a
     * member attribute hook that leaves every node untouched: the schema library calls it for each
     * member it publishes, under the name it publishes it with, which is what {@link
     * #outputRenames(Type)} records.
     *
     * <p>For profile-aware generation, a {@link HiddenMemberRecorder} for the generator's direction is
     * registered in both directions as a type attribute hook and as a second type attribute hook for the
     * {@code @JsonUnwrapped} members the Jackson module flattens into a type, which it drops from the
     * member walk; in the input direction as a member attribute hook, for the members the schema library
     * describes itself — those of a polymorphic base or an abstract type the describer leaves to it — and
     * the member scopes the describer builds properties from; and in the output direction as a second,
     * separate member attribute hook. None modifies a node, and the input direction's describer tells the same recorder
     * each property it describes, an unwrapped member included, and each any-setter whose extras it
     * describes. They are what {@link #hiddenMembers(Type)} records.
     *
     * <p>The Jakarta Validation module ({@code NOT_NULLABLE_FIELD_IS_REQUIRED}, {@code
     * INCLUDE_PATTERN_EXPRESSIONS}) is installed <strong>unconditionally, in every mode</strong> — it
     * is the floor: whatever it renders for a scoped field or getter is rendered whether or not a
     * {@link jakarta.validation.Validator} is supplied. A {@link MetadataConstraintSource} supplement,
     * present only when a {@code Validator} is supplied, is consulted on top of that floor by {@link
     * InputPropertyDescriber} — never in place of it — so a document generated with a validator still
     * renders every keyword {@code main} (no validator) would have rendered; see {@link
     * ConstraintSource} and {@link ResolvedConstraints} for the addition/correction split that keeps
     * the two from conflicting.
     */
    private static SchemaGenerator build(
            SchemaGeneratorConfigBuilder builder,
            InputPropertyDescriber describer,
            OutputPropertyNameResolver outputNames,
            HiddenMemberRecorder hiddenMembers) {
        builder.with(new JacksonModule());
        builder.with(new JakartaValidationModule(
                JakartaValidationOption.NOT_NULLABLE_FIELD_IS_REQUIRED,
                JakartaValidationOption.INCLUDE_PATTERN_EXPRESSIONS));
        builder.with(new Swagger2Module());
        if (describer != null) {
            builder.forTypesInGeneral().withCustomDefinitionProvider(describer);
        }
        if (outputNames != null) {
            builder.forFields()
                    .withIgnoreCheck(outputNames::isIgnored)
                    .withPropertyNameOverrideResolver(outputNames::resolve)
                    .withInstanceAttributeOverride(outputNames::recordPublished);
            builder.forMethods()
                    .withIgnoreCheck(outputNames::isIgnored)
                    .withPropertyNameOverrideResolver(outputNames::resolve)
                    .withInstanceAttributeOverride(outputNames::recordPublished);
        }
        if (hiddenMembers != null) {
            builder.forTypesInGeneral().withTypeAttributeOverride(hiddenMembers::recordDescribedType);
            builder.forTypesInGeneral().withTypeAttributeOverride(hiddenMembers::recordFlattenedMembers);
            if (describer != null) {
                builder.forFields().withInstanceAttributeOverride(hiddenMembers::recordBoundMember);
                builder.forMethods().withInstanceAttributeOverride(hiddenMembers::recordBoundMember);
            }
            if (outputNames != null) {
                builder.forFields().withInstanceAttributeOverride(hiddenMembers::recordPublishedMember);
                builder.forMethods().withInstanceAttributeOverride(hiddenMembers::recordPublishedMember);
            }
        }
        return new SchemaGenerator(builder.build());
    }

    /**
     * The output direction's view of a type: the serialization names the profile's mapper materializes
     * and the members it serializes, keyed by the exact member Victools is publishing, with the
     * property's internal and wire name as the fallback for a member the introspection does not link.
     *
     * <p>While a recording is open it also records, for each member the schema publishes, the name it
     * is published under beside the name it is serialized under, keeping the members whose two names
     * differ. Recording state is read and written only under the owning generator's instance lock.
     */
    private static final class OutputPropertyNameResolver {
        /** The report's order: declaring type, then member, then the two names for a same-named pair. */
        private static final Comparator<OutputRename> REPORT_ORDER = Comparator.comparing(OutputRename::declaringType)
                .thenComparing(OutputRename::member)
                .thenComparing(OutputRename::serializedName)
                .thenComparing(OutputRename::schemaName);

        private final ObjectMapper mapper;

        /**
         * The renamed published members of the generation being recorded, one entry per member however
         * often the generation reaches it, or {@code null} when no recording is open.
         */
        private Map<Member, OutputRename> recording;

        private record PropertyMetadata(String wireName, boolean visible) {}

        private record PropertyNames(
                Map<Member, PropertyMetadata> byMember,
                Map<String, PropertyMetadata> byInternalName,
                Map<String, Set<Member>> walkedFieldsByWireName) {}

        private final ClassValue<PropertyNames> namesByType = new ClassValue<>() {
            @Override
            protected PropertyNames computeValue(Class<?> type) {
                return introspect(type);
            }
        };

        private OutputPropertyNameResolver(ObjectMapper mapper) {
            this.mapper = mapper;
        }

        private String resolve(MemberScope<?, ?> scope) {
            PropertyMetadata property = metadata(scope);
            return property == null ? null : property.wireName();
        }

        private boolean isIgnored(MemberScope<?, ?> scope) {
            PropertyMetadata property = metadata(scope);
            return property != null && !property.visible();
        }

        /** Opens a recording for the generation about to run, discarding any earlier one. */
        private void beginRecording() {
            recording = new HashMap<>();
        }

        /**
         * The renames the open recording holds, in report order.
         *
         * @return an unmodifiable list, empty when no published member was renamed
         */
        private List<OutputRename> recordedRenames() {
            return recording.values().stream().sorted(REPORT_ORDER).toList();
        }

        /** Closes the recording, whether the generation it recorded succeeded or failed. */
        private void endRecording() {
            recording = null;
        }

        /**
         * The member attribute hook: the schema library calls it for each member it publishes, with the
         * name it publishes the member under, after the ignore checks and the name overrides have run.
         * It never modifies {@code attributes}, so it changes no document.
         *
         * <p>A member is recorded when a recording is open, the member is not a container's item view of
         * itself, the mapper's serialization introspection knows it, and the published name differs from
         * the serialized one.
         *
         * @param attributes the member's collected attributes, left untouched
         * @param scope      the published member, carrying the name it is published under
         * @param context    the generation context, unused
         */
        private void recordPublished(ObjectNode attributes, MemberScope<?, ?> scope, SchemaGenerationContext context) {
            if (recording == null) {
                return;
            }
            PropertyMetadata property = metadata(scope);
            if (property == null) {
                return;
            }
            String schemaName = scope.getSchemaPropertyName();
            if (schemaName.equals(property.wireName())) {
                return;
            }
            Member member = scope.getRawMember();
            recording.putIfAbsent(
                    member,
                    new OutputRename(
                            member.getDeclaringClass().getName(), member.getName(), property.wireName(), schemaName));
        }

        private PropertyMetadata metadata(MemberScope<?, ?> scope) {
            if (scope.isFakeContainerItemScope()) {
                return null;
            }
            PropertyNames names = namesByType.get(scope.getDeclaringType().getErasedType());
            PropertyMetadata byMember = names.byMember().get(scope.getRawMember());
            if (byMember != null) {
                return byMember;
            }
            PropertyMetadata byName = names.byInternalName().get(scope.getName());
            if (publishesTwoMembersUnderOneName(names, scope, byName)) {
                throw renameCollision(scope, byName);
            }
            return byName;
        }

        /**
         * Whether answering a renamed member with the property its rename lands on would publish two
         * walked members under one name: a {@code @Schema(name = ...)} landing on a property backed by
         * another field the schema library walks is the developer's error to resolve, while a
         * landed-on property no other walked field backs — the accessor pair behind a Lombok-style
         * {@code boolean isActive} — is described by this member alone.
         */
        private static boolean publishesTwoMembersUnderOneName(
                PropertyNames names, MemberScope<?, ?> scope, PropertyMetadata landedOn) {
            if (landedOn == null || scope.getName().equals(scope.getDeclaredName())) {
                return false;
            }
            if (landedOn.equals(names.byInternalName().get(scope.getDeclaredName()))) {
                return false;
            }
            for (Member field : names.walkedFieldsByWireName().getOrDefault(landedOn.wireName(), Set.of())) {
                if (!field.equals(scope.getRawMember())) {
                    return true;
                }
            }
            return false;
        }

        private static JsonSchemaGenerationException renameCollision(
                MemberScope<?, ?> scope, PropertyMetadata occupant) {
            return Diagnostics.failure(
                    "JSON Schema generation failed for "
                            + Diagnostics.typeIdentity(scope.getDeclaringType().getErasedType())
                            + ": member \""
                            + Diagnostics.truncate(scope.getDeclaredName(), Diagnostics.MAX_SHORT_IDENTITY_LENGTH)
                            + "\" is renamed to \""
                            + Diagnostics.truncate(scope.getName(), Diagnostics.MAX_SHORT_IDENTITY_LENGTH)
                            + "\", which another property already carries (whose wire name is \""
                            + Diagnostics.truncate(occupant.wireName(), Diagnostics.MAX_SHORT_IDENTITY_LENGTH)
                            + "\"); rename one of the two properties, or name them apart on the wire with"
                            + " @JsonProperty",
                    null);
        }

        /** The fields the schema library walks, grouped by the wire name each is described under. */
        private static Map<String, Set<Member>> walkedFieldsByWireName(
                Class<?> type, Map<Member, PropertyMetadata> members, Map<String, PropertyMetadata> internalNames) {
            Map<String, Set<Member>> fields = new HashMap<>();
            for (Class<?> current = type;
                    current != null && current != Object.class;
                    current = current.getSuperclass()) {
                for (Field field : current.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                        continue;
                    }
                    PropertyMetadata property = members.get(field);
                    if (property == null) {
                        property = internalNames.get(field.getName());
                    }
                    if (property != null && property.wireName() != null) {
                        fields.computeIfAbsent(property.wireName(), key -> new HashSet<>())
                                .add(field);
                    }
                }
            }
            Map<String, Set<Member>> copy = new HashMap<>();
            fields.forEach((wireName, backing) -> copy.put(wireName, Set.copyOf(backing)));
            return Map.copyOf(copy);
        }

        private PropertyNames introspect(Class<?> type) {
            JavaType javaType = mapper.getTypeFactory().constructType(type);
            BeanDescription description = mapper.getSerializationConfig().introspect(javaType);
            AnnotationIntrospector introspector =
                    mapper.getSerializationConfig().getAnnotationIntrospector();
            Map<Member, PropertyMetadata> members = new HashMap<>();
            Map<String, PropertyMetadata> internalNames = new HashMap<>();
            for (BeanPropertyDefinition property : description.findProperties()) {
                boolean visible = property.couldSerialize()
                        && propertyAccess(introspector, property) != JsonProperty.Access.WRITE_ONLY;
                PropertyMetadata metadata = new PropertyMetadata(property.getName(), visible);
                internalNames.put(property.getInternalName(), metadata);
                internalNames.put(property.getName(), metadata);
                for (AnnotatedMember member :
                        new AnnotatedMember[] {property.getField(), property.getGetter(), property.getSetter()}) {
                    if (member != null) {
                        members.put(member.getMember(), metadata);
                    }
                }
            }
            return new PropertyNames(
                    Map.copyOf(members),
                    Map.copyOf(internalNames),
                    walkedFieldsByWireName(type, members, internalNames));
        }

        private static JsonProperty.Access propertyAccess(
                AnnotationIntrospector introspector, BeanPropertyDefinition property) {
            AnnotatedMember[] members = {
                property.getGetter(), property.getSetter(), property.getField(), property.getConstructorParameter()
            };
            for (AnnotatedMember member : members) {
                if (member == null) {
                    continue;
                }
                JsonProperty.Access access = introspector.findPropertyAccess(member);
                if (access != null && access != JsonProperty.Access.AUTO) {
                    return access;
                }
            }
            return JsonProperty.Access.AUTO;
        }
    }

    /**
     * Generates a fresh, canonical Draft 2020-12 JSON Schema document for the given resolved
     * {@link Type}.
     *
     * <p>The accepted {@code Type} grammar is a non-null {@link Class}, including primitive and
     * array classes and a raw generic {@code Class}; a {@link ParameterizedType} whose optional
     * owner, raw type, and arguments are recursively resolved; and a {@link GenericArrayType}
     * whose component type is recursively resolved. {@code null}, a {@link
     * java.lang.reflect.TypeVariable}, a {@link java.lang.reflect.WildcardType}, any nested
     * occurrence of either unresolved form, and an unknown custom {@code Type} implementation are
     * rejected.
     *
     * <p>The returned document has every object member whose key is {@code default} and whose
     * value is exactly the string {@code ##default} removed, recursively, and every object's keys
     * recursively ordered by {@link String#compareTo(String)} UTF-16 code-unit order; arrays are
     * never reordered. The document is emitted as compact JSON through a generator-owned neutral
     * writer, never through the profile mapper, so the valid-document guarantee is independent of
     * payload-mapper serialization features.
     *
     * <p>Equal resolved types, annotations, construction mode, mapper configuration, selected
     * profile direction, and canonical override fragments produce byte-identical canonical
     * documents across independent generator instances and repeated calls. That holds across a
     * failure too: a call that fails restores the underlying generator's per-generation provider
     * state before propagating, so it leaves no trace in what later calls on this instance publish.
     *
     * <p>Stack exhaustion inside the underlying generator's recursive descent — the way a
     * pathologically deep type graph fails — is normalized like any other generation failure, so a
     * deep type does not escape the bounded failure contract merely because the JVM reports it as an
     * {@link Error}. A VM-level {@code Error} such as {@link OutOfMemoryError} or a {@link
     * LinkageError} is deliberately not normalized: it reports a condition of the runtime rather than
     * of the requested type, and propagates unchanged.
     *
     * <p>The returned text is exactly {@link #describe(Type)}'s {@link CanonicalSchema#json()} for the
     * same type: both run one generation, under the same lock and failure contract.
     *
     * @param type the resolved Java type to generate a schema for; must not be {@code null}
     * @return the canonical, compact Draft 2020-12 JSON Schema document as a {@code String}
     * @throws JsonSchemaGenerationException if {@code type} is outside the accepted grammar, if
     *                                        generation exhausts the stack, or if generation,
     *                                        override application, conflict detection, or
     *                                        canonicalization fails
     */
    public String generateCanonical(Type type) {
        return describe(type).json();
    }

    /**
     * Generates the canonical Draft 2020-12 JSON Schema document for the given resolved {@link Type},
     * exactly as {@link #generateCanonical(Type)} does, and binds it to a {@link RedactionManifest}
     * listing every reserved-name assertion in that document.
     *
     * <p>{@link CanonicalSchema#json()} is byte for byte the text {@link #generateCanonical(Type)}
     * returns for the same type, and {@code describe} has the same accepted type grammar, the same
     * per-instance lock, the same bounded {@link JsonSchemaGenerationException} failure contract, and
     * the same restoration of the underlying generator's per-generation state on failure.
     *
     * <p>The manifest's {@link RedactionManifest#pointers() pointers} are the sorted RFC 6901 pointers
     * of every reserved-name assertion in the finished document — a case-sensitively bound type's
     * {@code propertyNames} rule, or a case-insensitively bound type's reserved-name entry of its
     * {@code propertyNames} {@code allOf} — including every copy alias expansion or case-fold
     * publication makes of one, so removing exactly those locations leaves no reserved name in the
     * document in any spelling or fold. A {@code propertyNames} a profile override fragment declares
     * is never listed, and the manifest of an output-direction generator or of a {@link
     * #withVictoolsDefaults()} generator is always empty. The manifest's {@link
     * RedactionManifest#digest() digest} is that of the document's canonical bytes, so {@link
     * RedactionManifest#matches(String)} holds for {@link CanonicalSchema#json()}.
     *
     * @param type the resolved Java type to describe; must not be {@code null}
     * @return the canonical document and its redaction manifest
     * @throws JsonSchemaGenerationException if {@code type} is outside the accepted grammar, if
     *                                        generation exhausts the stack, or if generation,
     *                                        override application, conflict detection, or
     *                                        canonicalization fails
     */
    public CanonicalSchema describe(Type type) {
        TypeGrammar.requireGeneratable(type);
        // The whole operation — generation and canonicalization — is serialized per instance. Victools'
        // own thread-safety is deliberately not relied upon, and the custom definition provider is
        // shared by every call on this instance.
        synchronized (lock) {
            ObjectNode generated;
            try {
                generated = generator.generateSchema(type);
                // Applied first of the four post-generation passes, once the underlying schema library
                // has fully finished writing to every node (a scoped-member correction — "pattern" under
                // INCLUDE_PATTERN_EXPRESSIONS in particular — cannot be applied any earlier without the
                // library's own later write treating it as a conflicting value; see
                // InputPropertyDescriber#applyScopedConstraints). A no-op in every mode but the input
                // direction with an active Bean Validation supplement, which alone writes the marker.
                InputPropertyDescriber.applyDeferredScopedConstraints(generated);
                // Applied next, so an alias copy of a property schema is taken after its nullability
                // is final; a no-op in every mode but the input direction, which alone writes the mark.
                InputPropertyDescriber.applyNullability(generated);
                // Refused before expansion strips the key, and in every construction mode, because
                // expansion strips it whether or not this mode ever writes one.
                AliasExpansion.requireNoMarkerPropertyName(generated, type);
                // Expanded only now, once every reference node is final, so each alias spelling carries
                // an exact copy of the schema its property is published with.
                AliasExpansion.expand(generated);
                // Resolved only now, for the same reason: each folded entry of a case-insensitively bound
                // type becomes an exact copy of its member's finished schema. Before the reserved-name
                // guards are listed, so every guard such a copy carries is listed too; a no-op in every
                // mode but the input direction, which alone writes the placeholder.
                InputPropertyDescriber.resolveFoldedCopies(generated);
            } catch (RuntimeException | StackOverflowError aborted) {
                // StackOverflowError is caught with the runtime failures on purpose: exhausting the
                // stack is how a pathologically deep type graph fails inside the generator's own
                // recursive descent, which makes it a generation failure like any other. It is
                // unrelated to the VM-level conditions the next clause deliberately leaves alone.
                restoreProviderStateAfterAbortedGeneration(aborted);
                if (aborted instanceof JsonSchemaGenerationException alreadyBounded) {
                    throw alreadyBounded;
                }
                throw Diagnostics.failure(
                        "JSON Schema generation failed for " + Diagnostics.typeIdentity(type), aborted);
            } catch (Throwable aborted) {
                // Any other Error — OutOfMemoryError, a LinkageError — reports a VM-level condition
                // this module can neither describe nor recover from, and building a diagnostic for it
                // may well fail in turn, so it propagates unchanged. The provider state it aborted is
                // still restored on the way out.
                restoreProviderStateAfterAbortedGeneration(aborted);
                throw aborted;
            }
            List<String> reservedNameGuards;
            try {
                // Structural safety net: a document that conjoins disjoint explicit types is
                // unsatisfiable, and is refused before it can be canonicalized and handed to a consumer.
                DisjointTypeDetector.requireNoDisjointTypes(generated);
                if (suppressInapplicableNumericKeywords) {
                    // Wire-honesty: a Jakarta numeric-domain constraint (e.g. @DecimalMin)
                    // must not be advertised against a wire type an override replaced with a non-number.
                    NumericDomainKeywordFilter.suppressInapplicableNumericKeywords(generated);
                }
                // Every mode: a @DecimalString position is a string, so a numeric constraint on its property is
                // never advertised there; this pass also removes the fragment's private marker.
                NumericDomainKeywordFilter.suppressAtDecimalStrings(generated);
                if (describer != null) {
                    // Input direction only: a consumer such as the MCP hardener closes a non-root
                    // object by provenance (non-empty properties, no $ref, no declared
                    // additionalProperties of its own), and an allOf Victools left unconsolidated is
                    // exactly that shape. Folding it into one flat properties set is a normalization
                    // of the input direction's own document, never a semantic change to what either
                    // direction's schema accepts — see AllOfFold's class Javadoc for the equivalence
                    // argument and why the REST gate is indifferent to it.
                    AllOfFold.fold(generated);
                }
                // Last, in every construction mode, over the otherwise finished document: every copy of
                // a reserved-name guard that alias expansion or folded-copy resolution made is in place
                // by now, and removing the guard markers here keeps them out of the canonical text.
                reservedNameGuards = InputPropertyDescriber.listReservedNameGuards(generated);
            } catch (JsonSchemaGenerationException alreadyBounded) {
                throw alreadyBounded;
            } catch (RuntimeException failed) {
                // A walk failure is still a generation failure: it normalizes to the module's bounded
                // type rather than escaping as raw, unbounded third-party text.
                throw Diagnostics.failure(
                        "post-generation validation of the generated JSON Schema failed for "
                                + Diagnostics.typeIdentity(type),
                        failed);
            }
            try {
                String json = SchemaCanonicalizer.canonicalize(generated);
                return new CanonicalSchema(
                        json, new RedactionManifest(reservedNameGuards, RedactionManifest.digestOf(json)));
            } catch (JsonProcessingException | RuntimeException failed) {
                throw Diagnostics.failure(
                        "canonicalization of the generated JSON Schema failed for " + Diagnostics.typeIdentity(type),
                        failed);
            }
        }
    }

    /**
     * Output-direction generators only: every member reachable from {@code type} whose published
     * schema property name differs from the name Jackson serializes. Empty when none.
     *
     * <p>A member is reachable when the output document {@link #generateCanonical(Type)} publishes for
     * {@code type} describes it — as a property of the root, of a nested object, of a collection
     * element, or of a shared definition — and it is reported once however often the document reaches
     * it. Its {@link OutputRename#schemaName() schemaName} is the property name that document
     * publishes it under, and its {@link OutputRename#serializedName() serializedName} is the name the
     * profile mapper's serialization introspection gives it. A {@code @Schema(name = ...)} on a member
     * Jackson serializes under another name is the typical cause; a rename that lands on the serialized
     * name is not reported, and neither is a member the mapper's serialization introspection does not
     * know.
     *
     * <p>The OpenAPI publication consumes this report and refuses an output schema that carries a rename.
     *
     * <p>The list is ordered by {@link OutputRename#declaringType() declaringType}, then by {@link
     * OutputRename#member() member}, each by {@link String#compareTo(String)}, and is unmodifiable.
     *
     * <p>The call runs one generation of {@code type}, exactly as {@link #generateCanonical(Type)}
     * does, under the same per-instance lock: it has the same accepted type grammar, the same bounded
     * {@link JsonSchemaGenerationException} failure contract — including the refusal of a member
     * renamed onto a name another property carries — and the same restoration of the underlying
     * generator's per-generation state on failure. It changes nothing that a later call on this
     * instance publishes.
     *
     * @param type the resolved Java type whose output document to inspect; must not be {@code null}
     * @return the renamed members, in the order above; empty when none
     * @throws IllegalStateException         on any generator not built by forOutputProfile, including
     *                                        input-direction and victools-defaults generators
     * @throws JsonSchemaGenerationException if {@code type} is outside the accepted grammar, or if
     *                                        generation of its output document fails
     */
    public List<OutputRename> outputRenames(Type type) {
        if (outputNames == null) {
            throw new IllegalStateException("outputRenames answers only for a generator built by forOutputProfile;"
                    + " this generator was built for another construction mode and has no profile-mapper"
                    + " serialization names to compare against");
        }
        synchronized (lock) {
            outputNames.beginRecording();
            try {
                describe(type);
                return outputNames.recordedRenames();
            } finally {
                outputNames.endRecording();
            }
        }
    }

    /**
     * Input- and output-direction generators alike: every member and every type that the document
     * {@link #generateCanonical(Type)} publishes for {@code type} in this generator's direction
     * describes, and that carries {@code io.swagger.v3.oas.annotations.Hidden}, {@code
     * @Schema(hidden = true)}, or both. Empty when none.
     *
     * <p>Described means the root and every type the document describes — a nested object, a
     * collection or array element, an {@code Optional} payload, a shared definition, an input map
     * value, a polymorphic base described through its subtypes, and a type reached through a profile
     * override — every property it describes on them, every {@code @JsonUnwrapped} member whose
     * flattened content it describes, and every constant of an enum it describes. A member the document
     * does not describe is never reported: one whose {@code @Schema(hidden = true)} the generator honors
     * (on a field-bound or getter-described property's field or getter, or on a record component), one
     * the profile's mapper does not bind (input) or serialize (output), and a creator parameter the
     * input direction leaves out as joined to no member.
     *
     * <p>A described property is reported under each of its declarations that carries a marker: its
     * field, getter, setter, and creator parameter, as the profile mapper's introspection in this
     * generator's direction links them; in the input direction, a builder method and an any-setter whose
     * extra keys the document describes; and a method a described accessor overrides or implements, a
     * generic declaration included, under the class declaring it. A {@code @JsonUnwrapped} member, an
     * enum constant, and a type are reported as themselves. A marker counts when declared directly,
     * through a Jackson annotation bundle at any depth, or through the mix-in the profile's mapper
     * registers for the declaration's own class, which reports the mix-in's target. Each entry names its
     * marker ({@link HidingMarker}) and whether {@code @Schema(hidden = true)} on the property's own field,
     * or on its getter when the mapper sees no field, would leave the property out ({@link
     * HiddenMember#hideableBySchemaHidden()}).
     *
     * <p>Each declaration is reported once however often the document reaches it; an entry reached at
     * several positions is hideable only when it is at every one. The list is ordered by {@link
     * HiddenMember#declaringType() declaringType}, then by {@link HiddenMember#member() member}, each by
     * {@link String#compareTo(String)}, with a type's own entry, whose {@code member} is {@code null},
     * first within its declaring type; it is unmodifiable.
     *
     * <p>The call runs one generation of {@code type}, exactly as {@link #generateCanonical(Type)} does,
     * under the same per-instance lock: it has the same accepted type grammar, the same bounded {@link
     * JsonSchemaGenerationException} failure contract, and the same restoration of the underlying
     * generator's per-generation state on failure. It changes nothing that a later call on this
     * instance publishes.
     *
     * @param type the resolved Java type whose document to inspect; must not be {@code null}
     * @return the hidden members and types, ordered by {@link HiddenMember#declaringType()
     *         declaringType}, then by {@link HiddenMember#member() member}, with a type's own entry
     *         first; unmodifiable; empty when none
     * @throws IllegalStateException         on a victools-defaults generator (one built by neither
     *                                        forInputProfile nor forOutputProfile), before {@code
     *                                        type} is checked against the accepted grammar
     * @throws JsonSchemaGenerationException if {@code type} is outside the accepted grammar, or if
     *                                        generation of its document fails
     */
    public List<HiddenMember> hiddenMembers(Type type) {
        if (hiddenMembers == null) {
            throw new IllegalStateException("hiddenMembers answers only for a generator built by forInputProfile or"
                    + " forOutputProfile; this generator was built for another construction mode and records no"
                    + " hidden members");
        }
        synchronized (lock) {
            hiddenMembers.beginRecording();
            try {
                describe(type);
                return hiddenMembers.recordedMembers();
            } finally {
                hiddenMembers.endRecording();
            }
        }
    }

    /**
     * Restores the per-generation state the underlying generator's stateful providers hold, after a
     * generation call that exited abnormally.
     *
     * <p>At the pinned Victools version the configuration's {@code
     * resetAfterSchemaGenerationFinished()} is invoked as straight-line code immediately before the
     * finished document is returned, and the builder performing that generation carries no exception
     * handler anywhere — so the reset runs on the <em>success path only</em>. Some of the providers
     * the Swagger 2 module registers are stateful across exactly that boundary: the external-reference
     * provider latches the generation's <em>main</em> type on first use and clears it in that reset
     * and nowhere else. An aborted generation would therefore leave the main type pinned to the type
     * it failed on, and a later generation of a <em>different</em> root type carrying a type-level
     * {@code @Schema(ref = ...)} would publish a bare external {@code $ref} in place of that type's
     * schema — silently, with no exception, and for every later call until one succeeds. Since this
     * package's own {@link SchemaImplementationGuard} aborts generation by design, that is a
     * reachable outcome, not a theoretical one.
     *
     * <p>Calling the reset here restores exactly the invariant the success path maintains, through
     * the same public entry point and driving the same cascade. It cannot double-reset: the success
     * path never reaches this method.
     *
     * <p>The restoration must never displace the failure that triggered it — replacing a precise
     * generation failure with an unrelated one would cost far more than the state it recovers — so
     * anything the reset itself raises is recorded as a suppressed exception on the propagating
     * failure and otherwise ignored. The identity check guards the one input on which {@code
     * addSuppressed} throws by contract, and the bookkeeping is nested inside its own handler
     * because {@code addSuppressed} <em>allocates</em>: on a heap-exhausted JVM it can raise a
     * further {@link OutOfMemoryError} of its own, which would otherwise propagate in place of the
     * failure this method exists to preserve — on exactly the path where that failure matters most.
     *
     * <p>One limitation is stated rather than claimed away: an {@link Error} that lands mid-mutation
     * inside a JDK collection the generator maintains is outside what any reset can restore.
     *
     * @param aborted the failure that ended the generation and is about to propagate
     */
    private void restoreProviderStateAfterAbortedGeneration(Throwable aborted) {
        if (describer != null) {
            describer.resetAfterAbortedGeneration();
        }
        try {
            generator.getConfig().resetAfterSchemaGenerationFinished();
        } catch (Throwable resetFailed) {
            try {
                if (resetFailed != aborted) {
                    aborted.addSuppressed(resetFailed);
                }
            } catch (Throwable unrecordable) {
                // The failure that triggered the restoration must win unconditionally: recording the
                // restoration failure allocates, so it can fail in turn on the very JVM state that
                // makes this path matter. Losing the record is strictly better than losing the failure.
            }
        }
    }

    /**
     * The decimal-string fragment published for a property carrying {@code dev.vertique.json.DecimalString}, the
     * placement rule deciding where it applies, and the member-scope definition provider that applies it.
     *
     * <p>The annotation is recognised by its fully qualified name, {@value #ANNOTATION}: this module depends on
     * {@code vertique-json} at test scope only. The fragment's constants are stated here once and equal the
     * annotation's own: type {@value #TYPE}, format {@value #FORMAT}, {@code maxLength} {@value #MAX_LENGTH} and the
     * anchored plain-decimal pattern {@value #PATTERN}.
     *
     * <p>A property may hold a {@code BigDecimal} at the property itself or one container level around it: an
     * {@code Optional} (its content is the property's own value), an array, a declared type assignable to {@code
     * Collection} (its items) or to {@code Map} (its values; the key is never described by the annotation). The rule
     * mirrors the annotation's own Jackson serdes, so the generator and any mapper agree: the element must come from
     * the declared type's own last type argument, not from a supertype binding (a {@code class Prices extends
     * ArrayList<BigDecimal>} is refused), a wildcard argument is refused, and a nested container is one level too deep.
     * Any other declared type fails generation with a bounded diagnostic naming the property and holding no value.
     *
     * <p>Each published fragment carries the generator-private keyword {@link
     * NumericDomainKeywordFilter#DECIMAL_STRING_MARKER} until {@link
     * NumericDomainKeywordFilter#suppressAtDecimalStrings(JsonNode)} strips the numeric-domain keywords a member
     * constraint added beside it and removes the keyword. A profile override fragment carrying it is refused.
     */
    static final class DecimalStringProperty {

        /** The fully qualified name of the annotation. */
        static final String ANNOTATION = "dev.vertique.json.DecimalString";

        /** The fragment's {@code type}. */
        static final String TYPE = "string";

        /** The fragment's {@code format}. */
        static final String FORMAT = "decimal";

        /** The fragment's {@code maxLength}: the longest accepted or written plain form, in characters. */
        static final int MAX_LENGTH = 100;

        /** The fragment's {@code pattern}: the anchored plain-decimal grammar. */
        static final String PATTERN = "^-?[0-9]+(\\.[0-9]+)?$";

        /** Where a property holds its {@code BigDecimal} values. */
        enum Shape {
            /** The property itself, or an {@code Optional}'s content. */
            VALUE,
            /** The items of an array or a collection. */
            ITEMS,
            /** The values of a map. */
            VALUES
        }

        private DecimalStringProperty() {}

        /**
         * Whether one of {@code annotations} is the decimal-string annotation, by its fully qualified name.
         *
         * @param annotations the annotations to inspect, possibly {@code null}
         * @return {@code true} when the annotation is among them
         */
        static boolean carriedBy(Iterable<Annotation> annotations) {
            if (annotations == null) {
                return false;
            }
            for (Annotation annotation : annotations) {
                if (ANNOTATION.equals(annotation.annotationType().getName())) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Whether a reflected element carries the decimal-string annotation.
         *
         * @param element the field, method or parameter, possibly {@code null}
         * @return {@code true} when the element carries the annotation
         */
        static boolean carriedBy(AnnotatedElement element) {
            return element != null && carriedBy(Arrays.asList(element.getAnnotations()));
        }

        /**
         * Whether any member of a Jackson property carries the decimal-string annotation: its field, getter, setter
         * or creator parameter. Jackson merges a property's annotations across exactly these members, so the
         * annotation on any one of them applies to the property in either direction. An accessor Jackson cannot
         * resolve (two setters it cannot rank) counts as absent here: whether such a property can be described at
         * all is left to the path that describes it, exactly as for a property without the annotation.
         *
         * @param definition the Jackson property
         * @return {@code true} when one of its members carries the annotation
         */
        static boolean carriedBy(BeanPropertyDefinition definition) {
            List<AnnotatedMember> members = new ArrayList<>();
            members.add(accessor(definition::getField));
            members.add(accessor(definition::getGetter));
            members.add(accessor(definition::getSetter));
            definition.getConstructorParameters().forEachRemaining(members::add);
            for (AnnotatedMember member : members) {
                if (member != null && carriedBy(member.annotations())) {
                    return true;
                }
            }
            return false;
        }

        /** One accessor of a Jackson property, or {@code null} when Jackson cannot resolve conflicting ones. */
        private static AnnotatedMember accessor(Supplier<? extends AnnotatedMember> lookup) {
            try {
                return lookup.get();
            } catch (IllegalArgumentException conflicting) {
                return null;
            }
        }

        /**
         * The shape of an annotated property, or a failure when its declared type is none of the supported shapes.
         *
         * @param type     the property's resolved type
         * @param declared the member's declared generic type, read for a wildcard argument; possibly {@code null}
         * @param owner    the type declaring the property, named in the diagnostic
         * @param property the property's name, named in the diagnostic
         * @return the shape
         * @throws JsonSchemaGenerationException when the declared type is none of the supported shapes
         */
        static Shape require(JavaType type, Type declared, Class<?> owner, String property) {
            Shape shape = shape(type, declared);
            if (shape == null) {
                throw Diagnostics.failure(
                        "@DecimalString on property '"
                                + Diagnostics.truncate(property, Diagnostics.MAX_SHORT_IDENTITY_LENGTH)
                                + "' of " + Diagnostics.typeIdentity(owner) + " ("
                                + Diagnostics.typeIdentity(type == null ? null : type.getRawClass())
                                + ") is not supported: use BigDecimal, Optional<BigDecimal>, BigDecimal[],"
                                + " List/Set/Collection<BigDecimal> or Map<K, BigDecimal>, one container level only",
                        null);
            }
            return shape;
        }

        /**
         * The shape of a property's type, or {@code null} when it is none of the supported shapes.
         *
         * @param type     the property's resolved type
         * @param declared the member's declared generic type, possibly {@code null}
         * @return the shape, or {@code null}
         */
        static Shape shape(JavaType type, Type declared) {
            if (type == null || hasWildcard(declared)) {
                return null;
            }
            if (type.hasRawClass(BigDecimal.class)) {
                return Shape.VALUE;
            }
            if (type.hasRawClass(Optional.class)) {
                // By its type argument, not as a reference type: without a mapper (the default mode) Jackson's
                // type factory models Optional as a plain generic type.
                return type.containedTypeCount() == 1 && type.containedType(0).hasRawClass(BigDecimal.class)
                        ? Shape.VALUE
                        : null;
            }
            JavaType content = type.getContentType();
            if (content == null || !content.hasRawClass(BigDecimal.class)) {
                return null;
            }
            if (type.isArrayType()) {
                return Shape.ITEMS;
            }
            if (type.isReferenceType()) {
                return null;
            }
            // The element must come from the declared type's own type arguments, not from a supertype binding.
            int bindings = type.containedTypeCount();
            if (bindings == 0 || !type.containedType(bindings - 1).hasRawClass(BigDecimal.class)) {
                return null;
            }
            Class<?> raw = type.getRawClass();
            if (Map.class.isAssignableFrom(raw)) {
                return Shape.VALUES;
            }
            return Collection.class.isAssignableFrom(raw) ? Shape.ITEMS : null;
        }

        /** Jackson and the schema library resolve a wildcard to its bound, so the declared type is read for one. */
        private static boolean hasWildcard(Type declared) {
            if (declared instanceof ParameterizedType parameterized) {
                for (Type argument : parameterized.getActualTypeArguments()) {
                    if (argument instanceof WildcardType) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * The declared generic type of a reflected member: a field's type, a one-argument method's parameter, or
         * any other method's return type.
         *
         * @param member the reflected member, possibly {@code null}
         * @return the declared type, or {@code null}
         */
        static Type declaredType(Member member) {
            if (member instanceof Field field) {
                return field.getGenericType();
            }
            if (member instanceof Method method) {
                Type[] parameters = method.getGenericParameterTypes();
                return parameters.length == 1 ? parameters[0] : method.getGenericReturnType();
            }
            return null;
        }

        /**
         * The declared generic type of a Jackson member, including a creator parameter.
         *
         * @param member the Jackson member, possibly {@code null}
         * @return the declared type, or {@code null}
         */
        static Type declaredType(AnnotatedMember member) {
            if (member instanceof AnnotatedParameter parameter) {
                Member owner = parameter.getOwner() == null
                        ? null
                        : parameter.getOwner().getMember();
                Type[] parameters =
                        owner instanceof Executable executable ? executable.getGenericParameterTypes() : null;
                return parameters != null && parameter.getIndex() < parameters.length
                        ? parameters[parameter.getIndex()]
                        : null;
            }
            return member == null ? null : declaredType(member.getMember());
        }

        /**
         * The published schema of an annotated property: the fragment, or an array or object schema holding it.
         *
         * @param shape  the property's shape
         * @param config the active configuration, supplying the node factory
         * @return a new schema node
         */
        static ObjectNode schema(Shape shape, SchemaGeneratorConfig config) {
            ObjectNode fragment = config.createObjectNode();
            fragment.put("type", TYPE);
            fragment.put("format", FORMAT);
            fragment.put("maxLength", MAX_LENGTH);
            fragment.put("pattern", PATTERN);
            fragment.put(NumericDomainKeywordFilter.DECIMAL_STRING_MARKER, true);
            if (shape == Shape.VALUE) {
                return fragment;
            }
            ObjectNode container = config.createObjectNode();
            if (shape == Shape.ITEMS) {
                container.put("type", "array");
                container.set("items", fragment);
            } else {
                container.put("type", "object");
                container.set("additionalProperties", fragment);
            }
            return container;
        }

        /**
         * The Jackson type of a schema-library type, through {@code types}.
         *
         * @param resolved the schema library's resolved type
         * @param types    the type factory
         * @return the Jackson type
         */
        static JavaType javaType(ResolvedType resolved, TypeFactory types) {
            if (resolved.isArray()) {
                return types.constructArrayType(javaType(resolved.getArrayElementType(), types));
            }
            List<ResolvedType> parameters = resolved.getTypeParameters();
            if (parameters.isEmpty()) {
                return types.constructType((Type) resolved.getErasedType());
            }
            JavaType[] arguments = new JavaType[parameters.size()];
            for (int i = 0; i < arguments.length; i++) {
                arguments[i] = javaType(parameters.get(i), types);
            }
            return types.constructParametricType(resolved.getErasedType(), arguments);
        }

        /**
         * Fails with a bounded diagnostic naming the property when {@code type}'s any-getter or any-setter
         * carries the annotation: such a member has no property of its own to publish as a string, and the
         * annotation's serdes refuse it.
         *
         * @param mapper the mapper whose introspection finds the members
         * @param type   the bean type to inspect
         * @throws JsonSchemaGenerationException when its any-getter or any-setter carries the annotation
         */
        static void requireNoAnyMember(ObjectMapper mapper, Class<?> type) {
            String name = type.getName();
            if (type.isPrimitive()
                    || type.isArray()
                    || type.isEnum()
                    || type.isAnnotation()
                    || name.startsWith("java.")
                    || name.startsWith("javax.")
                    || name.startsWith("jakarta.")
                    || name.startsWith("com.fasterxml.jackson.")) {
                return;
            }
            AnnotatedMember getter;
            AnnotatedMember setter;
            try {
                JavaType javaType = mapper.constructType(type);
                getter = mapper.getSerializationConfig().introspect(javaType).findAnyGetter();
                setter = mapper.getDeserializationConfig().introspect(javaType).findAnySetterAccessor();
            } catch (RuntimeException unavailable) {
                // Jackson cannot introspect the type: the schema library and the mapper report that themselves.
                return;
            }
            for (AnnotatedMember member : Arrays.asList(getter, setter)) {
                if (member != null && carriedBy(member.annotations())) {
                    throw Diagnostics.failure(
                            "@DecimalString on property '"
                                    + Diagnostics.truncate(member.getName(), Diagnostics.MAX_SHORT_IDENTITY_LENGTH)
                                    + "' of " + Diagnostics.typeIdentity(type)
                                    + " is not supported on a @JsonAnyGetter or @JsonAnySetter member",
                            null);
                }
            }
        }

        /** Refuses a type whose any-getter or any-setter carries the annotation, and supplies no definition. */
        private static final class AnyMemberGuard implements CustomDefinitionProviderV2 {

            /** The types already inspected. */
            private final Set<Class<?>> inspected = ConcurrentHashMap.newKeySet();

            @Override
            public CustomDefinition provideCustomSchemaDefinition(ResolvedType type, SchemaGenerationContext context) {
                Class<?> raw = type.getErasedType();
                if (inspected.add(raw)) {
                    ObjectMapper mapper = context.getGeneratorConfig().getObjectMapper();
                    try {
                        requireNoAnyMember(mapper, raw);
                    } catch (JsonSchemaGenerationException misplaced) {
                        inspected.remove(raw);
                        throw misplaced;
                    }
                }
                return null;
            }
        }

        /**
         * Registers the member-scope provider for fields and methods; called before any other member-scope
         * provider, so an annotated property is decided ahead of the profile-override and declared-type paths.
         *
         * @param builder the configuration builder
         */
        static void register(SchemaGeneratorConfigBuilder builder) {
            builder.forTypesInGeneral().withCustomDefinitionProvider(new AnyMemberGuard());
            builder.forFields().withCustomDefinitionProvider(new Provider<FieldScope>());
            builder.forMethods().withCustomDefinitionProvider(new Provider<MethodScope>());
        }

        /**
         * Supplies the decimal-string schema for a field or getter whose Jackson property carries the annotation,
         * with the member's own attributes (description, constraints) added beside it, and fails for a misplaced
         * annotation.
         *
         * <p>The property is found through the configuration's own {@link ObjectMapper} (the profile's mapper, or
         * the schema library's default one), so an annotation on the property's setter or creator parameter counts
         * exactly as Jackson counts it when it writes the property.
         *
         * @param <M> the member scope type
         */
        private static final class Provider<M extends MemberScope<?, ?>>
                implements CustomPropertyDefinitionProvider<M> {

            /** The fields and getters of each described type whose Jackson property carries the annotation. */
            private final Map<Class<?>, Set<Member>> annotatedByType = new ConcurrentHashMap<>();

            @Override
            public CustomPropertyDefinition provideCustomSchemaDefinition(M scope, SchemaGenerationContext context) {
                if (scope.isFakeContainerItemScope()) {
                    return null;
                }
                Member raw = scope.getRawMember();
                ObjectMapper mapper = context.getGeneratorConfig().getObjectMapper();
                Class<?> target =
                        scope.getDeclarationDetails().getSchemaTargetType().getErasedType();
                if (!(raw instanceof AnnotatedElement element && carriedBy(element))
                        && !annotatedByType
                                .computeIfAbsent(target, type -> annotatedMembers(mapper, type))
                                .contains(raw)) {
                    return null;
                }
                Shape shape = require(
                        javaType(scope.getDeclaredType(), mapper.getTypeFactory()),
                        declaredType(raw),
                        scope.getDeclaringType().getErasedType(),
                        scope.getDeclaredName());
                return new CustomPropertyDefinition(
                        schema(shape, context.getGeneratorConfig()), CustomDefinition.AttributeInclusion.YES);
            }

            /**
             * The fields and getters of {@code type}'s Jackson properties that carry the annotation on any member;
             * empty when Jackson cannot introspect the type, which leaves every member to the schema library.
             */
            private static Set<Member> annotatedMembers(ObjectMapper mapper, Class<?> type) {
                Set<Member> members = new HashSet<>();
                List<BeanPropertyDefinition> definitions;
                try {
                    definitions = mapper.getSerializationConfig()
                            .introspect(mapper.constructType(type))
                            .findProperties();
                } catch (RuntimeException unavailable) {
                    return members;
                }
                for (BeanPropertyDefinition definition : definitions) {
                    if (carriedBy(definition)) {
                        for (AnnotatedMember member :
                                Arrays.asList(accessor(definition::getField), accessor(definition::getGetter))) {
                            if (member != null) {
                                members.add(member.getMember());
                            }
                        }
                    }
                }
                return members;
            }
        }
    }

    /**
     * Turns the alias plans the input-direction resolver left in a finished document into published
     * alias spellings and the rules that state which spellings may appear.
     *
     * <p>Expansion runs over the whole document, after generation and before canonicalization, so a
     * copied schema carries resolved references rather than placeholders, and it removes every plan it
     * reads, so no published document carries the plan keyword.
     */
    static final class AliasExpansion {

        /**
         * The temporary, generator-private keyword each alias plan is carried under; it never survives
         * into a published document.
         *
         * <p>Carrying the plan out of band — an {@code IdentityHashMap} from the definition node to its
         * plan, applied after generation — was built and measured, and does not work: the {@code
         * ObjectNode} a type-attribute override is handed is not the node that reaches the finished
         * document. Across 924 generations of a measured corpus, 132 recorded plans matched
         * zero document nodes by identity, and 60 matched only by value equality, which cannot be used
         * because two structurally equal definitions are indistinguishable. The pinned Victools version
         * rebuilds definition nodes on the way into the document, so identity cannot carry a plan and
         * the marker must live in the document.
         *
         * <p>The marker is therefore made safe rather than invisible: a document publishing a property
         * under this exact wire name is refused by {@link #requireNoMarkerPropertyName}, and a profile
         * override fragment carrying it on a schema object is refused when the profile is validated
         * (see {@link #fragmentCarriesMarker}), so the only occurrences expansion strips at a schema
         * position are the plans the generator wrote. Literal data — the value of a {@code const},
         * {@code enum}, {@code default}, {@code examples} or {@code example} member — is never
         * inspected, stripped, or executed.
         */
        static final String MARKER = "x-vertique-alias-plan";

        /** The plan member carrying whether the profile's mapper forbids several spellings. */
        static final String STRICT = "strict";

        /** The plan member carrying each aliased property's spellings, keyed by its own wire name. */
        static final String ALIASES = "aliases";

        /**
         * The keywords whose value is JSON data rather than schema: none of the walks descends into
         * one, so a data object carrying {@link #MARKER} is neither stripped, executed as a plan, nor
         * read as a published property.
         *
         * <p>An exclusion rather than an allowlist of subschema keywords, deliberately: expansion must
         * reach every position the generator places a plan at, and an allowlist that missed one would
         * leave that plan unexpanded and its aliases undescribed.
         */
        private static final Set<String> LITERAL_KEYWORDS = Set.of("const", "enum", "default", "examples", "example");

        /**
         * The keywords whose value is an object keyed by names rather than by keywords: its members are
         * schemas whatever they are called, so a property named {@code const} is still descended.
         */
        private static final Set<String> NAMED_MEMBER_KEYWORDS =
                Set.of("properties", "patternProperties", "$defs", "dependentSchemas");

        /**
         * Every generator-private keyword a profile override fragment may not carry on a schema object,
         * in the order {@link #fragmentCarriesMarker} checks each schema object for them.
         */
        private static final List<String> PRIVATE_KEYWORDS = List.of(
                MARKER,
                InputPropertyDescriber.NULLABLE_MARKER,
                InputPropertyDescriber.SCOPED_CONSTRAINTS_MARKER,
                InputPropertyDescriber.RESERVED_NAME_GUARD_MARKER,
                InputPropertyDescriber.FOLDED_COPY_MARKER,
                NumericDomainKeywordFilter.DECIMAL_STRING_MARKER);

        private AliasExpansion() {}

        /**
         * Refuses a document in which some object would publish a property whose wire name is exactly
         * {@link #MARKER} — whether it already publishes one, or whether expansion would publish one
         * under that name for an alias spelling.
         *
         * <p>The keyword is reserved to the plan, so a property published under it would share its name
         * with the generator's own bookkeeping, and a spelling equal to it would be published by the
         * very expansion that reads the plan naming it. Both are refused here, before expansion runs,
         * in every construction mode. The plan itself is written as a direct child of a definition
         * node and never as a key inside a {@code properties} object, so only the genuine collision is
         * caught. The descent visits schema positions only: a {@code properties} object or a plan
         * inside literal data is data and is never refused.
         *
         * @param node the document, or one of its nodes during the descent
         * @param type the type being generated, named in the diagnostic
         * @throws JsonSchemaGenerationException if any object publishes, or would publish by expansion,
         *                                        a property under {@link #MARKER}
         */
        static void requireNoMarkerPropertyName(JsonNode node, Type type) {
            requireNoMarkerPropertyName(node, type, newVisitedSet());
        }

        /**
         * The descent of {@link #requireNoMarkerPropertyName(JsonNode, Type)}, carrying the nodes it has
         * already inspected.
         *
         * @param node    the document, or one of its nodes during the descent
         * @param type    the type being generated, named in the diagnostic
         * @param visited the nodes already inspected, by identity
         */
        private static void requireNoMarkerPropertyName(JsonNode node, Type type, Set<JsonNode> visited) {
            walkSchemaPositions(node, false, visited, schema -> {
                JsonNode properties = schema.get("properties");
                if (properties != null && properties.isObject() && properties.has(MARKER)) {
                    throw markerCollision(type, "rename the property on the wire (for example with @JsonProperty)");
                }
                if (planListsMarkerSpelling(schema.get(MARKER))) {
                    throw markerCollision(
                            type,
                            "rename the alias spelling expansion would publish under it (for example with"
                                    + " @JsonAlias)");
                }
            });
        }

        /**
         * Returns the generator-private keyword a profile override fragment carries as a member of a
         * schema object at any depth, if any. {@link #MARKER} in such a position is not a plan the
         * generator wrote: expansion would silently strip it, or execute it as a plan against the
         * enclosing schema, so the fragment is refused when the profile is validated. The describer's
         * own private keywords — {@link InputPropertyDescriber#NULLABLE_MARKER}, {@link
         * InputPropertyDescriber#SCOPED_CONSTRAINTS_MARKER}, {@link
         * InputPropertyDescriber#RESERVED_NAME_GUARD_MARKER}, and {@link
         * InputPropertyDescriber#FOLDED_COPY_MARKER} — and the decimal-string fragment's {@link
         * NumericDomainKeywordFilter#DECIMAL_STRING_MARKER} are refused the same way, for the same reason; the
         * reserved-name guard keyword would also make the redaction manifest list an assertion the
         * generator did not emit as a reserved-name guard, and the folded-copy keyword would have its
         * schema object replaced by a copy of a published member's schema, or fail generation. Literal
         * data is not inspected, so a {@code const} or {@code enum} value may carry the keyword as an
         * ordinary member.
         *
         * @param fragment the parsed fragment
         * @return the first such keyword found, visiting schema objects parent before children and
         *     checking each for {@link #PRIVATE_KEYWORDS} in order, or {@code null} when no schema object
         *     in the fragment carries one
         */
        static String fragmentCarriesMarker(JsonNode fragment) {
            String[] found = {null};
            walkSchemaPositions(fragment, false, newVisitedSet(), schema -> {
                for (String keyword : PRIVATE_KEYWORDS) {
                    if (found[0] == null && schema.has(keyword)) {
                        found[0] = keyword;
                    }
                }
            });
            return found[0];
        }

        /**
         * Visits every object at a schema position of a document, parent before children, never
         * entering literal data; the entry point the describer's post-generation walk shares.
         *
         * @param node    the document
         * @param visitor the action applied to each schema object
         */
        static void walkSchemaPositions(JsonNode node, Consumer<ObjectNode> visitor) {
            walkSchemaPositions(node, false, newVisitedSet(), visitor);
        }

        /**
         * Visits every object at a schema position of a document, parent before children, and never
         * enters literal data.
         *
         * <p>A member of a schema object is descended unless its keyword is one of {@link
         * #LITERAL_KEYWORDS}; a member of a {@link #NAMED_MEMBER_KEYWORDS} object is a schema whatever
         * its name, so it is always descended and the object itself, which is not a schema, is not
         * visited. An array's elements are descended, because an array reached here is a list of
         * subschemas. Children are read after the visitor runs, so a member the visitor adds is walked
         * and a member it removes is not.
         *
         * @param node         the node to walk
         * @param namedMembers whether {@code node} is an object keyed by names rather than keywords
         * @param visited      the nodes already walked, by identity
         * @param visitor      the action applied to each schema object
         */
        private static void walkSchemaPositions(
                JsonNode node, boolean namedMembers, Set<JsonNode> visited, Consumer<ObjectNode> visitor) {
            if (node == null || !node.isContainerNode() || !visited.add(node)) {
                return;
            }
            if (!(node instanceof ObjectNode object)) {
                for (JsonNode element : children(node)) {
                    walkSchemaPositions(element, false, visited, visitor);
                }
                return;
            }
            if (!namedMembers) {
                visitor.accept(object);
            }
            for (Map.Entry<String, JsonNode> member : new ArrayList<>(object.properties())) {
                String keyword = member.getKey();
                JsonNode value = member.getValue();
                if (namedMembers) {
                    walkSchemaPositions(value, false, visited, visitor);
                } else if (!LITERAL_KEYWORDS.contains(keyword)) {
                    walkSchemaPositions(
                            value, NAMED_MEMBER_KEYWORDS.contains(keyword) && value.isObject(), visited, visitor);
                }
            }
        }

        /**
         * Whether an alias plan lists {@link #MARKER} as one of a property's spellings, which expansion
         * would publish as a property wire name.
         *
         * @param marker the plan carried by a definition node, or {@code null} when it carries none
         * @return {@code true} when some property's spellings name the keyword
         */
        private static boolean planListsMarkerSpelling(JsonNode marker) {
            if (marker == null || !marker.isObject()) {
                return false;
            }
            for (JsonNode spellings : children(marker.path(ALIASES))) {
                for (JsonNode spelling : spellings) {
                    if (MARKER.equals(spelling.asText())) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * The refusal for a property the document publishes, or would publish by expansion, under
         * {@link #MARKER}: one bounded diagnostic naming the type and the reserved name, differing only
         * in the rename it suggests.
         *
         * @param type   the type being generated
         * @param remedy the rename that resolves the collision
         * @return the failure to throw
         */
        private static JsonSchemaGenerationException markerCollision(Type type, String remedy) {
            return Diagnostics.failure(
                    "JSON Schema generation failed for " + Diagnostics.typeIdentity(type)
                            + ": it publishes a property named \"" + MARKER
                            + "\", which is reserved by the generator's alias expansion; " + remedy,
                    null);
        }

        /**
         * Applies and removes every alias plan the document carries, at any schema position and any
         * depth. Literal data — the value of a {@link #LITERAL_KEYWORDS} member — is never entered.
         *
         * @param node the document, or one of its nodes during the descent
         */
        static void expand(JsonNode node) {
            expand(node, newVisitedSet());
        }

        /**
         * The descent of {@link #expand(JsonNode)}, carrying the nodes it has already expanded.
         *
         * <p>A node reached twice is expanded once: the second visit would find its plan already
         * removed, so the guard changes no document and only bounds a descent the pinned schema library
         * cannot currently make cyclic, because it emits a reference rather than sharing a node.
         *
         * @param node    the document, or one of its nodes during the descent
         * @param visited the nodes already expanded, by identity
         */
        private static void expand(JsonNode node, Set<JsonNode> visited) {
            walkSchemaPositions(node, false, visited, schema -> {
                JsonNode marker = schema.remove(MARKER);
                if (marker != null) {
                    apply(schema, marker);
                }
            });
        }

        /**
         * A fresh set of document nodes compared by identity, so two structurally equal definitions are
         * still walked separately and only a node literally reached twice is skipped.
         *
         * @return the empty visited set
         */
        private static Set<JsonNode> newVisitedSet() {
            return Collections.newSetFromMap(new IdentityHashMap<>());
        }

        /**
         * The child nodes of a container, copied out before the descent so that a node removed or added
         * during expansion never invalidates the iteration.
         *
         * @param node the container node
         * @return its children, in document order
         */
        private static List<JsonNode> children(JsonNode node) {
            List<JsonNode> children = new ArrayList<>();
            node.elements().forEachRemaining(children::add);
            return children;
        }

        /**
         * Publishes one definition's alias spellings and appends its rules.
         *
         * <p>A spelling is published only where the owning property's own entry exists in the finished
         * {@code properties} object, and never over an entry already published under that spelling, so
         * expansion never displaces another property's description.
         *
         * @param definition the definition the plan was carried in
         * @param marker     the plan itself, already removed from the definition
         */
        private static void apply(ObjectNode definition, JsonNode marker) {
            boolean strict = marker.path(STRICT).asBoolean(false);
            JsonNode properties = definition.get("properties");
            if (properties == null || !properties.isObject()) {
                return;
            }
            ObjectNode published = (ObjectNode) properties;
            List<JsonNode> rules = new ArrayList<>();
            Iterator<Map.Entry<String, JsonNode>> plans = marker.path(ALIASES).fields();
            while (plans.hasNext()) {
                Map.Entry<String, JsonNode> plan = plans.next();
                String wireName = plan.getKey();
                JsonNode own = published.get(wireName);
                if (own == null) {
                    // The property's own wire name is not published here, so there is no schema to copy
                    // and nothing to state a rule about; its spellings stay reserved instead.
                    continue;
                }
                List<String> spellings = new ArrayList<>();
                spellings.add(wireName);
                for (JsonNode alias : plan.getValue()) {
                    String spelling = alias.asText();
                    if (published.has(spelling)) {
                        // Never displace another property's own description.
                        continue;
                    }
                    published.set(spelling, own.deepCopy());
                    spellings.add(spelling);
                }
                if (spellings.size() == 1) {
                    continue;
                }
                JsonNode rule = ruleFor(definition, wireName, spellings, strict);
                if (rule != null) {
                    rules.add(rule);
                }
            }
            appendRules(definition, rules);
        }

        /**
         * The rule stating which of a property's spellings may appear, or {@code null} when the profile
         * needs none: a lenient profile leaves an optional property unconstrained, because its mapper
         * accepts every spelling the binder sees.
         *
         * @param definition the definition, whose top-level {@code required} list an aliased property
         *                   leaves because the rule states its requirement instead
         * @param wireName   the property's own wire name
         * @param spellings  its own wire name followed by every published spelling
         * @param strict     whether the profile forbids several spellings at once
         * @return the rule, or {@code null} when none is needed
         */
        private static JsonNode ruleFor(
                ObjectNode definition, String wireName, List<String> spellings, boolean strict) {
            boolean required = removeRequired(definition, wireName);
            if (required) {
                ObjectNode rule = JsonNodeFactory.instance.objectNode();
                ArrayNode branches = rule.putArray(strict ? "oneOf" : "anyOf");
                spellings.forEach(spelling -> branches.add(requiredBranch(spelling)));
                return rule;
            }
            if (!strict) {
                return null;
            }
            ObjectNode rule = JsonNodeFactory.instance.objectNode();
            ArrayNode branches = rule.putArray("oneOf");
            spellings.forEach(spelling -> branches.add(requiredBranch(spelling)));
            // The none-present branch: without it a body omitting the property entirely satisfies no
            // branch, and an optional property would have become required.
            ObjectNode nonePresent = JsonNodeFactory.instance.objectNode();
            ArrayNode present = nonePresent.putObject("not").putArray("anyOf");
            spellings.forEach(spelling -> present.add(requiredBranch(spelling)));
            branches.add(nonePresent);
            return rule;
        }

        /**
         * Appends a definition's rules: combined in one {@code allOf}, or standing alone when there is
         * exactly one rule and the definition does not already carry its keyword.
         *
         * @param definition the definition being expanded
         * @param rules      the rules to append, possibly empty
         */
        private static void appendRules(ObjectNode definition, List<JsonNode> rules) {
            if (rules.isEmpty()) {
                return;
            }
            if (rules.size() == 1) {
                String keyword = rules.get(0).fieldNames().next();
                if (!definition.has(keyword)) {
                    definition.setAll((ObjectNode) rules.get(0));
                    return;
                }
            }
            JsonNode allOf = definition.get("allOf");
            ArrayNode target = allOf != null && allOf.isArray() ? (ArrayNode) allOf : definition.putArray("allOf");
            rules.forEach(target::add);
        }

        /**
         * One rule branch: a spelling being present, carrying {@code required} alone, because the MCP
         * hardener closes any object that carries {@code properties}.
         *
         * @param spelling the spelling the branch requires
         * @return the branch
         */
        private static ObjectNode requiredBranch(String spelling) {
            ObjectNode branch = JsonNodeFactory.instance.objectNode();
            branch.putArray("required").add(spelling);
            return branch;
        }

        /**
         * Removes a property's own wire name from the definition's top-level {@code required} list,
         * reporting whether it was there, and drops an emptied list entirely.
         *
         * @param definition the definition being expanded
         * @param wireName   the property's own wire name
         * @return {@code true} when the property was required
         */
        private static boolean removeRequired(ObjectNode definition, String wireName) {
            JsonNode required = definition.get("required");
            if (required == null || !required.isArray()) {
                return false;
            }
            ArrayNode names = (ArrayNode) required;
            boolean found = false;
            for (int index = names.size() - 1; index >= 0; index--) {
                if (wireName.equals(names.get(index).asText())) {
                    names.remove(index);
                    found = true;
                }
            }
            if (names.isEmpty()) {
                definition.remove("required");
            }
            return found;
        }
    }
}
