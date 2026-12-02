// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json.schema;

import static dev.vertique.json.schema.SchemaAssertions.assertCanonicalForm;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.JsonSchemaFragment;
import dev.vertique.core.json.JsonSchemaTypeOverride;
import dev.vertique.json.DefaultJsonProfileRegistry;
import dev.vertique.json.Jackson2JsonProfileCodec;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A {@code Map<K,V>} property, parameter, extras value, collection item, or nested map is described,
 * on the input direction only, with {@code V}'s own schema — including a type-use constraint on {@code
 * V} and {@code V}'s own declared constraints, both through the shared value-position renderer — as
 * the map's {@code additionalProperties} schema. A {@code V} of {@code JsonNode}, {@code TreeNode}, or
 * another unconstrained value type stays unconstrained; an {@code Optional<T>}-valued map entry
 * inherits the renderer's own null-and-constraint rendering.
 *
 * <p>Every document is generated under the registry's built-in {@code vertique} profile, matching the
 * package's other unit proofs, except where a test declares its own profile (the override companion).
 */
class MapValueDescriptionTest {

    // --- Generation helpers ---

    private static JsonProfileCodec profile() {
        return new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of("vertique"));
    }

    private static JsonNode inputDocument(Class<?> type) {
        return assertCanonicalForm(
                AnnotationJsonSchemaGenerator.forInputProfile(profile()).generateCanonical(type));
    }

    private static JsonNode inputDocument(Class<?> type, JsonProfileCodec customProfile) {
        return assertCanonicalForm(
                AnnotationJsonSchemaGenerator.forInputProfile(customProfile).generateCanonical(type));
    }

    private static JsonNode outputDocument(Class<?> type) {
        return assertCanonicalForm(
                AnnotationJsonSchemaGenerator.forOutputProfile(profile()).generateCanonical(type));
    }

    /**
     * Follows a local {@code $ref} into the document's own definitions, so a proof reads the same
     * schema whether the generator inlined the value type or shared it under {@code $defs}.
     *
     * @param document the whole document, which owns the definitions
     * @param node     the node that may be a reference
     * @return the referenced schema, or {@code node} when it is not a local reference
     */
    private static JsonNode resolve(JsonNode document, JsonNode node) {
        JsonNode reference = node.path("$ref");
        if (!reference.isTextual() || !reference.asText().startsWith("#/")) {
            return node;
        }
        return document.at(reference.asText().substring(1));
    }

    /**
     * Returns a named property's own schema, resolved through a {@code $ref} when present.
     *
     * @param document the whole document
     * @param name     the property name
     * @return the resolved property schema
     */
    private static JsonNode property(JsonNode document, String name) {
        return resolve(document, document.path("properties").path(name));
    }

    /**
     * Returns a map-typed schema's own {@code additionalProperties} value schema, resolved through a
     * {@code $ref} when present, failing when the schema declares none at all.
     *
     * @param document the whole document, printed on failure
     * @param mapSchema the map's own (already-resolved) schema
     * @param subject   the fixture name and position, for the failure message
     * @return the resolved {@code additionalProperties} schema
     */
    private static JsonNode additionalProperties(JsonNode document, JsonNode mapSchema, String subject) {
        assertTrue(
                mapSchema.has("additionalProperties"),
                subject + " must describe its map value through additionalProperties; document: " + document);
        return resolve(document, mapSchema.get("additionalProperties"));
    }

    // --- A Map<K,V> property describes V's own schema, including a type-use constraint ---

    @Test
    @DisplayName("A Map<K,V> property describes V's own schema, including a type-use constraint, as"
            + " additionalProperties")
    void mapValueDescribesTheValueTypesOwnSchemaIncludingATypeUseConstraint() {
        JsonNode document = inputDocument(TypeUseHolder.class);
        JsonNode tags = property(document, "tags");
        JsonNode additional = additionalProperties(document, tags, "TypeUseHolder.tags");

        assertEquals(
                "{\"maxLength\":3,\"type\":\"string\"}",
                additional.toString(),
                "tags.additionalProperties must describe the type-use-constrained String schema, not"
                        + " {\"type\":\"object\"}; document: " + document);
    }

    @Test
    @DisplayName("Sensitivity proof: the output-direction generator's own rendering is unaffected")
    void outputDirectionMapValueRenderingIsUnaffectedByTheOverlay() {
        JsonNode document = outputDocument(TypeUseHolder.class);
        JsonNode tags = property(document, "tags");

        assertFalse(
                tags.has("additionalProperties"),
                "the output-direction generator must not route a map position through the"
                        + " input-only renderer extension; document: " + document);
    }

    @Test
    @DisplayName("the type-use overlay is applied per position, not baked into a shared $defs entry")
    void typeUseOverlayIsAppliedPerPositionNotIntoASharedDefinition() {
        JsonNode document = inputDocument(TypeUseLeakageHolder.class);

        JsonNode constrained =
                additionalProperties(document, property(document, "constrained"), "TypeUseLeakageHolder.constrained");
        JsonNode plain = additionalProperties(document, property(document, "plain"), "TypeUseLeakageHolder.plain");

        assertEquals(
                3,
                constrained.path("maxLength").asInt(-1),
                "the constrained member's own additionalProperties must carry maxLength: 3, proving the"
                        + " overlay is not baked into a shared type-scope definition; document: " + document);
        assertFalse(
                plain.has("maxLength"),
                "an unconstrained sibling member of the same underlying Map<String, String> type must not"
                        + " inherit the constrained member's own overlay; document: " + document);
    }

    @Test
    @DisplayName("A Map subclass's supertype type-use constraint is rendered as a type and as a property")
    void mapSubclassSupertypeTypeUseConstraintIsRenderedAsTypeAndAsProperty() {
        JsonNode asType = inputDocument(Tags.class);
        JsonNode asProperty = inputDocument(TagsHolder.class);

        assertEquals(
                3,
                additionalProperties(asType, asType, "Tags (as type)")
                        .path("maxLength")
                        .asInt(-1),
                "Tags's own supertype type-use constraint must render maxLength: 3 when Tags is the root"
                        + " type; document: " + asType);
        assertEquals(
                3,
                additionalProperties(asProperty, property(asProperty, "tags"), "TagsHolder.tags")
                        .path("maxLength")
                        .asInt(-1),
                "Tags's own supertype type-use constraint must render maxLength: 3 at a named property"
                        + " position too; document: " + asProperty);
    }

    @Test
    @DisplayName("A further Map subclass with no type argument of its own follows the supertype chain")
    void mapSubclassSupertypeChainFollowsToTheFurthestSupertype() {
        JsonNode document = inputDocument(A.class);

        assertEquals(
                3,
                additionalProperties(document, document, "A (as type)")
                        .path("maxLength")
                        .asInt(-1),
                "A declares no type argument of its own: the overlay source must follow the supertype"
                        + " chain to Tags's own getAnnotatedSuperclass(), not stop one level short;"
                        + " document: " + document);
    }

    // --- A Map<K, Bean> and a Map<K, Optional<Bean>> property describe the value type's schema ---

    @Test
    @DisplayName("A Map<K, Bean> property describes the bean value type's own schema as additionalProperties")
    void mapValueDescribesABeanValueTypesOwnSchemaAsAdditionalProperties() {
        JsonNode document = inputDocument(BeanHolder.class);
        JsonNode labels = additionalProperties(document, property(document, "labels"), "BeanHolder.labels");

        assertEquals(
                3,
                labels.path("properties").path("name").path("maxLength").asInt(-1),
                "labels.additionalProperties must describe Plain's own schema, including name's own"
                        + " maxLength: 3; document: " + document);
    }

    @Test
    @DisplayName("A Map<K, Optional<Bean>> property describes the bean value type's schema marked nullable")
    void mapValueDescribesAnOptionalBeanValueTypesOwnSchemaMarkedNullable() {
        JsonNode document = inputDocument(OptionalBeanHolder.class);
        JsonNode opts = property(document, "opts");

        assertTrue(
                opts.has("additionalProperties"),
                "opts must describe its Optional<Plain> value through additionalProperties; document: " + document);
        JsonNode additional = resolve(document, opts.get("additionalProperties"));
        JsonNode nonNull = nonNullBranch(document, additional);

        assertAll(
                () -> assertTrue(
                        isMarkedNullable(additional),
                        "opts.additionalProperties must be marked nullable, through the renderer's own"
                                + " Optional step; document: " + document),
                () -> assertEquals(
                        3,
                        nonNull.path("properties")
                                .path("name")
                                .path("maxLength")
                                .asInt(-1),
                        "the non-null branch must still describe Plain's own maxLength: 3; document: " + document));
    }

    @Test
    @DisplayName("Sensitivity proof: a Map<K, JsonNode> property stays unconstrained")
    void mapValueOfJsonNodeStaysUnconstrained() {
        JsonNode document = inputDocument(JsonNodeHolder.class);
        JsonNode raw = property(document, "raw");

        assertEquals(
                "{\"type\":\"object\"}",
                raw.toString(),
                "a Map<String, JsonNode> property must stay open — no additionalProperties member at all"
                        + " — this is the unconstrained control;"
                        + " document: " + document);
    }

    // --- A map value whose type would itself be refused at a named position refuses at startup ---

    @Test
    @DisplayName("A map value of a refused type fails router construction, naming the override remedy")
    void mapValueOfARefusedTypeFailsRouterConstructionWithTheOverrideRemedy() {
        JsonSchemaGenerationException failure = assertThrows(
                JsonSchemaGenerationException.class, () -> AnnotationJsonSchemaGenerator.forInputProfile(profile())
                        .generateCanonical(RefusedMapValueHolder.class));

        assertTrue(
                failure.getMessage().contains("whose wire shape the generator cannot describe"),
                () -> "unexpected message: " + failure.getMessage());
        assertTrue(
                failure.getMessage().contains("JsonSchemaTypeOverride"),
                () -> "the message must name the remedy, JsonSchemaTypeOverride; was: " + failure.getMessage());
    }

    @Test
    @DisplayName("Sensitivity proof: an override-declared map value type succeeds")
    void mapValueOfAnOverrideDeclaredTypeSucceeds() {
        JsonProfileCodec withOverride = overrideProfile(
                RefusedValue.class,
                JsonSchemaFragment.parse("{\"type\":\"string\",\"format\":\"marker-map-value-override\"}"));

        JsonNode document = inputDocument(RefusedMapValueHolder.class, withOverride);
        JsonNode additional =
                additionalProperties(document, property(document, "values"), "RefusedMapValueHolder.values");

        assertEquals(
                "marker-map-value-override",
                additional.path("format").asText(null),
                "an override declared for the refused value type must apply at the map-value position,"
                        + " proving the refusal is specific to the undeclared type, not every map value;"
                        + " document: " + document);
    }

    // --- A member-level additionalProperties annotation on a Map-typed member is ignored ---

    @Test
    @DisplayName("A member-level or getter-level additionalProperties annotation on a Map-typed member is"
            + " ignored, with a WARN log line only when the annotation is present")
    void memberLevelAdditionalPropertiesOnAMapTypedMemberIsIgnoredWithAWarnLog() {
        assertAll(
                () -> assertIgnoredWithWarning(MemberLevelTrue.class, "MemberLevelTrue", true),
                () -> assertIgnoredWithWarning(MemberLevelFalse.class, "MemberLevelFalse", true),
                () -> assertIgnoredWithWarning(GetterLevelTrue.class, "GetterLevelTrue", true),
                () -> assertIgnoredWithWarning(GetterLevelFalse.class, "GetterLevelFalse", true),
                () -> assertIgnoredWithWarningNested(NestedHolderOfMemberLevelTrue.class, "MemberLevelTrue-nested"),
                () -> assertIgnoredWithWarningNested(NestedHolderOfMemberLevelFalse.class, "MemberLevelFalse-nested"),
                () -> assertIgnoredWithWarningNested(NestedHolderOfGetterLevelTrue.class, "GetterLevelTrue-nested"),
                () -> assertIgnoredWithWarningNested(NestedHolderOfGetterLevelFalse.class, "GetterLevelFalse-nested"),
                () -> assertIgnoredWithWarning(NoAnnotationControl.class, "NoAnnotationControl", false));
    }

    private static void assertIgnoredWithWarning(Class<?> type, String subject, boolean expectWarning) {
        List<String> warnings = new ArrayList<>();
        JsonNode document = captureWarnings(warnings, () -> inputDocument(type));
        JsonNode attributes = additionalProperties(document, property(document, "attributes"), subject + ".attributes");

        assertEquals(
                "{\"type\":\"string\"}",
                attributes.toString(),
                subject + " must render attributes.additionalProperties identically to the no-annotation"
                        + " control, regardless of TRUE/FALSE; document: " + document);
        assertWarningPresence(warnings, subject, expectWarning);
    }

    private static void assertIgnoredWithWarningNested(Class<?> type, String subject) {
        List<String> warnings = new ArrayList<>();
        JsonNode document = captureWarnings(warnings, () -> inputDocument(type));
        JsonNode resolvedNested = property(document, "nested");
        JsonNode nestedAttributes = additionalProperties(
                document,
                resolve(document, resolvedNested.path("properties").path("attributes")),
                subject + ".nested.attributes");

        assertEquals(
                "{\"type\":\"string\"}",
                nestedAttributes.toString(),
                subject + " (nested) must render attributes.additionalProperties identically to the"
                        + " no-annotation control; document: " + document);
        assertWarningPresence(warnings, subject, true);
    }

    private static void assertWarningPresence(List<String> warnings, String subject, boolean expectWarning) {
        if (expectWarning) {
            assertTrue(
                    warnings.stream()
                            .anyMatch(message -> message.contains("attributes")
                                    && message.contains("has no effect on the generated input schema")),
                    subject + " must emit a WARNING naming the member 'attributes' and stating the"
                            + " annotation has no effect on the generated input schema; captured: " + warnings);
        } else {
            assertTrue(
                    warnings.isEmpty(),
                    subject + " (no annotation) must emit no WARNING at all; captured: " + warnings);
        }
    }

    @Test
    @DisplayName("Sensitivity proof: a class-level FALSE on a bean value type still closes it")
    void classLevelFalseOnABeanValueTypeStillClosesIt() {
        JsonNode document = inputDocument(ClosedBeanHolder.class);
        JsonNode detail = property(document, "detail");
        JsonNode resolvedDetail = resolve(document, detail);

        assertTrue(
                resolvedDetail.path("additionalProperties").isBoolean()
                        && !resolvedDetail.path("additionalProperties").asBoolean(),
                "a class-level @Schema(additionalProperties = FALSE) on a bean (non-Map) value type must"
                        + " still close it — the ignore rule is scoped to a Map-typed member or"
                        + " getter specifically; document: " + document);
    }

    // --- A nested map inside an any-setter's own extras value is described ---

    @Test
    @DisplayName("A nested map inside an any-setter's own extras value is described through the shared renderer")
    void nestedMapInsideAnySetterExtrasIsDescribed() {
        JsonNode document = inputDocument(NestedMapExtrasHolder.class);

        assertTrue(
                document.has("additionalProperties"),
                "the outer extras must describe additionalProperties;" + " document: " + document);
        JsonNode outer = resolve(document, document.get("additionalProperties"));
        JsonNode inner = additionalProperties(document, outer, "NestedMapExtrasHolder (outer extras)");

        assertEquals(
                3,
                inner.path("maxLength").asInt(-1),
                "the inner map's own value schema must carry maxLength: 3, described through the shared"
                        + " renderer at both nesting levels; document: " + document);
    }

    @Test
    @DisplayName("Sensitivity proof: a non-nested any-setter extras value is unaffected")
    void plainAnySetterExtrasValueUnaffectedByNestedMapFixture() {
        JsonNode document = inputDocument(PlainMapExtrasHolder.class);

        assertEquals(
                "{\"type\":\"string\"}",
                document.path("additionalProperties").toString(),
                "a plain, non-nested Map<String, String> any-setter extras value must render"
                        + " {\"type\":\"string\"}, unaffected by the nested-map fixture; document: " + document);
    }

    // --- A self-referential Map subclass renders a bounded cycle (CWE-674): its own value type recurses
    // back to itself, and ValuePositionRenderer.hasOverlayAnywhere(JavaType, AnnotatedType) walks that
    // content type with no visited set. It terminates regardless: Jackson's own TypeFactory represents
    // the self-referential value slot as a "[recursive type; ...]" placeholder, which is not map-like, so
    // hasOverlayAnywhere stops after one level; and the describer's own inProgress guard resolves the
    // type-level cycle as a $ref back to the describer's OWN $defs entry (or to the root), exactly as it
    // does for a self-referential bean at a named position. A recursive map DTO is therefore a
    // legitimate, bounded schema; the refusal of inline re-entry does not apply to a type-level $ref
    // cycle. The four tests below pin this bounded behaviour as a regression guard: a change to either
    // mechanism (the placeholder or the inProgress guard) that reintroduced unbounded recursion, or that
    // silently substituted a reflection-built shape for the describer-driven $ref cycle, must fail one
    // of them. ---

    /**
     * A self-referential {@link RecursiveMap} at a named property position does not overflow the stack
     * (CWE-674). Jackson's {@code TypeFactory} resolves the
     * value slot to a {@code [recursive type; ...]} placeholder rather than re-entering the map-like
     * content type, so {@code ValuePositionRenderer.hasOverlayAnywhere} stops after one level; the
     * describer's own {@code inProgress} guard then renders the type-level cycle as a {@code $ref} back to
     * {@link RecursiveMap}'s own {@code $defs} entry. A change to either the placeholder representation or
     * the {@code inProgress} guard that reintroduced unbounded recursion, or that silently substituted a
     * reflection-built shape for the describer-driven cycle, would turn this test red.
     */
    @Test
    @DisplayName("A self-referential Map subclass as a property renders"
            + " a bounded $ref cycle, never a StackOverflowError")
    void selfReferentialMapSubclassAsAPropertyRendersABoundedRefCycle() {
        JsonNode document = assertNoStackOverflow(() -> inputDocument(RecursiveMapHolder.class));

        assertEquals(
                "{\"$defs\":{\"RecursiveMap\":{\"additionalProperties\":{\"$ref\":\"#/$defs/RecursiveMap\"},"
                        + "\"type\":\"object\"}},\"$schema\":\"https://json-schema.org/draft/2020-12/schema\","
                        + "\"properties\":{\"tree\":{\"$ref\":\"#/$defs/RecursiveMap\"}},\"type\":\"object\"}",
                document.toString(),
                "tree must resolve to the describer's own RecursiveMap $defs entry, whose own"
                        + " additionalProperties is a $ref back to itself — a bounded type-level cycle, not a"
                        + " reflection-built or inline shape; document: " + document);
    }

    /**
     * {@link RecursiveMap} as the document's own root type does not overflow the stack (CWE-674). The
     * same placeholder-plus-inProgress-guard mechanism resolves the cycle back to the document root
     * itself ({@code {"$ref":"#"}}), since the root has no named {@code $defs} entry of its own. A change to
     * either mechanism would turn this test red.
     */
    @Test
    @DisplayName(
            "A self-referential Map subclass as the root renders a" + " bounded $ref cycle, never a StackOverflowError")
    void selfReferentialMapSubclassAsTheRootRendersABoundedRefCycle() {
        JsonNode document = assertNoStackOverflow(() -> inputDocument(RecursiveMap.class));

        assertEquals(
                "{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\","
                        + "\"additionalProperties\":{\"$ref\":\"#\"},\"type\":\"object\"}",
                document.toString(),
                "the root's own additionalProperties must be a $ref back to the document root (\"#\"), the"
                        + " root-position analogue of the $defs cycle; document: " + document);
    }

    /**
     * Mutually recursive {@link MapA}/{@link MapB} (a two-map cycle) do not overflow the stack
     * (CWE-674): Jackson's recursive-type placeholder stops the renderer's overlay pre-check after one
     * level and the provider's own inProgress guard closes the type-level cycle as a {@code $ref}.
     * Which of the two types receives the named {@code $defs} entry, and whether the other is inlined
     * once inside it, is the schema library's own definition-naming choice (a type referenced once is
     * inlined), so this test asserts the cycle structurally rather than pinning that layout: the
     * property resolves to a named entry, every level on the way is a described object, and the chain
     * closes back to that same entry. A change that let the cycle unroll, overflow, or fall back to a
     * reflection-built definition would turn this test red.
     */
    @Test
    @DisplayName("Mutually recursive Map subclasses (a two-map cycle)"
            + " render a bounded $ref cycle, never a StackOverflowError")
    void mutuallyRecursiveMapSubclassesRenderABoundedRefCycle() {
        JsonNode document = assertNoStackOverflow(() -> inputDocument(MapAHolder.class));

        String reference = document.path("properties").path("a").path("$ref").asText();
        assertTrue(reference.startsWith("#/$defs/"), "a must resolve to a named $defs entry; document: " + document);
        JsonNode entry = document.at(reference.substring(1));
        assertEquals(
                "object", entry.path("type").asText(), "the named entry is a described object; document: " + document);
        JsonNode level = entry;
        boolean closed = false;
        for (int depth = 0; depth < 4 && !closed; depth++) {
            JsonNode value = level.path("additionalProperties");
            assertFalse(value.isMissingNode(), "every level describes its map value; document: " + document);
            if (value.has("$ref")) {
                assertEquals(
                        reference,
                        value.path("$ref").asText(),
                        "the cycle closes back to the named entry; document: " + document);
                closed = true;
            } else {
                assertEquals(
                        "object",
                        value.path("type").asText(),
                        "an inlined level is a described object; document: " + document);
                level = value;
            }
        }
        assertTrue(closed, "the two-map cycle must close within four levels; document: " + document);
    }

    /**
     * A self-referential {@link RecursiveMap} as an any-setter's own extras value does not overflow the
     * stack (CWE-674), through the same placeholder-plus-inProgress-guard mechanism as the
     * named-property case. A change to either mechanism would turn this test red.
     */
    @Test
    @DisplayName("A self-referential Map subclass as an any-setter's"
            + " own value renders a bounded $ref cycle, never a StackOverflowError")
    void selfReferentialMapSubclassAsAnAnySetterValueRendersABoundedRefCycle() {
        JsonNode document = assertNoStackOverflow(() -> inputDocument(RecursiveMapAnySetterHolder.class));

        assertEquals(
                "{\"$defs\":{\"RecursiveMap\":{\"additionalProperties\":{\"$ref\":\"#/$defs/RecursiveMap\"},"
                        + "\"type\":\"object\"}},\"$schema\":\"https://json-schema.org/draft/2020-12/schema\","
                        + "\"additionalProperties\":{\"$ref\":\"#/$defs/RecursiveMap\"},\"type\":\"object\"}",
                document.toString(),
                "the outer extras must resolve to the describer's own RecursiveMap $defs entry, whose own"
                        + " additionalProperties is a $ref back to itself; document: " + document);
    }

    @Test
    @DisplayName("Control: a nested but finite Map subclass chain still renders")
    void nestedButFiniteMapSubclassChainStillRenders() {
        JsonNode document = inputDocument(OuterHolder.class);
        JsonNode outer = additionalProperties(document, property(document, "o"), "OuterHolder.o");
        JsonNode inner = additionalProperties(document, outer, "OuterHolder.o (Outer's own additionalProperties)");

        assertEquals(
                3,
                inner.path("maxLength").asInt(-1),
                "o.additionalProperties.additionalProperties must describe Inner's own value type's"
                        + " maxLength: 3 — a nested but finite Map subclass chain must still render, proving"
                        + " a genuine cycle is rendered as a bounded $ref while every nested"
                        + " Map subclass still renders; document: " + document);
    }

    // --- Fixtures: self-referential and mutually recursive Map subclasses (CWE-674) ---

    /** A Map subclass whose own value type is itself: a direct self-reference (CWE-674). */
    static class RecursiveMap extends HashMap<String, RecursiveMap> {}

    /** A body type describing {@link RecursiveMap} at a named property position. */
    static final class RecursiveMapHolder {

        /** The self-referential map value under test. */
        public RecursiveMap tree;
    }

    /** The first half of a two-map cycle: {@code MapA}'s own value type is {@link MapB}. */
    static class MapA extends HashMap<String, MapB> {}

    /** The second half of a two-map cycle: {@code MapB}'s own value type is {@link MapA}. */
    static class MapB extends HashMap<String, MapA> {}

    /** A body type describing {@link MapA} at a named property position. */
    static final class MapAHolder {

        /** The mutually recursive map value under test. */
        public MapA a;
    }

    /** An any-setter whose own extras value is the self-referential {@link RecursiveMap}. */
    static final class RecursiveMapAnySetterHolder {

        /** The any-setter's backing storage: a self-referential map value. */
        @JsonAnySetter
        public Map<String, RecursiveMap> extras = new LinkedHashMap<>();
    }

    /** A finite (non-recursive) Map subclass whose own value type carries a type-use constraint. */
    static class Inner extends HashMap<String, @Size(max = 3) String> {}

    /** A further, still-finite Map subclass whose own value type is {@link Inner}. */
    static class Outer extends HashMap<String, Inner> {}

    /** A body type describing {@link Outer} at a named property position — the finite-chain control. */
    static final class OuterHolder {

        /** The nested-but-finite map value under test. */
        public Outer o;
    }

    // --- A Map subclass that reorders its own type parameters resolves the value slot through the
    // type-parameter binding Jackson itself resolves, not through the fixed positional index [1] of the
    // declaration site's own type arguments; see ValuePositionRenderer.mapValueSlot(AnnotatedType) ---

    @Test
    @DisplayName("A reordered Map subclass's own type-use constraint on the value slot is rendered")
    void reorderedMapSubclassTypeUseConstraintOnTheValueSlotIsRendered() {
        JsonNode document = inputDocument(ReorderedByNumberHolder.class);
        JsonNode additional =
                additionalProperties(document, property(document, "byNumber"), "ReorderedByNumberHolder.byNumber");

        assertEquals(
                "{\"maxLength\":3,\"type\":\"string\"}",
                additional.toString(),
                "byNumber's value slot (V, written first on Reordered<V, K>) carries @Size(max = 3): the"
                        + " overlay must be read off the type-parameter binding Jackson itself resolves for"
                        + " the value (index 0 of the written arguments), not off the fixed positional index"
                        + " [1], which is the key slot for this reordered subclass; document: " + document);
    }

    @Test
    @DisplayName("A reordered Map subclass's key-slot annotation is never applied to the value")
    void reorderedMapSubclassKeySlotAnnotationIsNeverAppliedToTheValue() {
        JsonNode document = inputDocument(ReorderedByLabelHolder.class);
        JsonNode additional =
                additionalProperties(document, property(document, "byLabel"), "ReorderedByLabelHolder.byLabel");

        assertEquals(
                "{\"type\":\"string\"}",
                additional.toString(),
                "byLabel's key slot (K, written second on Reordered<V, K>) carries @Size(max = 3), not the"
                        + " value slot (String): the overlay must never be misapplied onto the value merely"
                        + " because it sits at the fixed positional index [1]; document: " + document);
    }

    @Test
    @DisplayName("A reordered Map subclass any-setter's own type-use constraint on the value slot is rendered")
    void reorderedMapSubclassAnySetterTypeUseConstraintOnTheValueSlotIsRendered() {
        JsonNode document = inputDocument(ReorderedAnySetterByNumberHolder.class);
        JsonNode additional =
                additionalProperties(document, document, "ReorderedAnySetterByNumberHolder (any-setter extras)");

        assertEquals(
                "{\"maxLength\":3,\"type\":\"string\"}",
                additional.toString(),
                "the any-setter's own value slot (V, written first) carries @Size(max = 3): the overlay"
                        + " must reach the same value-slot binding through the member-based"
                        + " mapValueSlotOfMember(Member); document: "
                        + document);
    }

    @Test
    @DisplayName("A reordered Map subclass any-setter's own key-slot annotation is never applied to the value")
    void reorderedMapSubclassAnySetterKeySlotAnnotationIsNeverAppliedToTheValue() {
        JsonNode document = inputDocument(ReorderedAnySetterByLabelHolder.class);
        JsonNode additional =
                additionalProperties(document, document, "ReorderedAnySetterByLabelHolder (any-setter extras)");

        assertEquals(
                "{\"type\":\"string\"}",
                additional.toString(),
                "the any-setter's own key slot (K, written second) carries @Size(max = 3), not the value"
                        + " slot (String): it must never be misapplied onto the value; document: " + document);
    }

    @Test
    @DisplayName("A two-level reordered Map subclass chain's own value-slot constraint is rendered")
    void reorderedMapSubclassSupertypeChainTypeUseConstraintOnTheValueSlotIsRendered() {
        JsonNode document = inputDocument(ReorderedTagsHolder.class);
        JsonNode additional =
                additionalProperties(document, property(document, "byNumber"), "ReorderedTagsHolder.byNumber");

        assertEquals(
                "{\"maxLength\":3,\"type\":\"string\"}",
                additional.toString(),
                "ReorderedTags extends Reordered<@Size(max = 3) String, Integer>: the intermediate"
                        + " supertype's own value slot sits at index 0 of its written arguments (V is written"
                        + " first on Reordered<V, K>); the supertype-chain overlay source"
                        + " (mapValueSlotOfClass) must"
                        + " resolve the same value-slot binding, not the fixed positional index [1]; document: "
                        + document);
    }

    // --- An EnumMap<K,V> property is described as a map, like Map<K,V> ---

    @Test
    @DisplayName("An EnumMap<K,V> property is described exactly like the Map<K,V> property it binds as")
    void enumMapPropertyIsDescribedLikeTheEquivalentMapProperty() {
        JsonNode document = inputDocument(EnumMapHolder.class);

        JsonNode byTier = property(document, "byTier");
        assertEquals(
                "{\"additionalProperties\":{\"type\":\"integer\"},\"type\":\"object\"}",
                byTier.toString(),
                "an EnumMap binds as a map, so its schema must be an object whose additionalProperties is the"
                        + " value type's schema, not an unconstrained {}; document: " + document);
        assertEquals(
                property(document, "plainByTier"),
                byTier,
                "EnumMap<K,V> and Map<K,V> must publish the same schema; document: " + document);
        assertEquals(
                property(document, "constrainedPlainByTier"),
                property(document, "constrainedByTier"),
                "a type-use constraint on an EnumMap value must render as on a Map value; document: " + document);
        JsonNode item = resolve(document, property(document, "items").path("items"));
        assertEquals(
                resolve(document, property(document, "plainItems").path("items")),
                item,
                "an EnumMap collection item must render as a Map item; document: " + document);
        assertEquals(
                "{\"additionalProperties\":{\"type\":\"integer\"},\"type\":\"object\"}",
                item.toString(),
                "an EnumMap collection item must be described as a map, not {}; document: " + document);
        assertEquals(
                resolve(document, property(document, "plainNested").path("additionalProperties")),
                resolve(document, property(document, "nested").path("additionalProperties")),
                "an EnumMap map value must render as a Map value; document: " + document);
    }

    // --- Optional/nullability helpers, mirroring OptionalExtrasAndMapValueNullTest ---

    private static boolean isNullMarker(JsonNode node) {
        return "null".equals(node.path("type").asText(null));
    }

    private static boolean isMarkedNullable(JsonNode schema) {
        JsonNode anyOf = schema.path("anyOf");
        if (anyOf.isArray()) {
            for (JsonNode branch : anyOf) {
                if (isNullMarker(branch)) {
                    return true;
                }
            }
            return false;
        }
        JsonNode type = schema.path("type");
        if (type.isArray()) {
            for (JsonNode entry : type) {
                if ("null".equals(entry.asText(null))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static JsonNode nonNullBranch(JsonNode document, JsonNode schema) {
        JsonNode anyOf = schema.path("anyOf");
        if (anyOf.isArray()) {
            for (JsonNode branch : anyOf) {
                if (!isNullMarker(branch)) {
                    return resolve(document, branch);
                }
            }
        }
        return resolve(document, schema);
    }

    // --- Warning-capture helper ---

    /**
     * Runs {@code generation}, capturing every {@code WARNING}-level record published through the
     * emitting class's own {@code System.Logger}-backed JUL logger while it runs.
     *
     * @param warnings   the accumulator, appended in publish order
     * @param generation the generation action, returning the generated document
     * @return the document {@code generation} returned
     */
    private static JsonNode captureWarnings(List<String> warnings, java.util.function.Supplier<JsonNode> generation) {
        Logger logger = Logger.getLogger(InputPropertyDescriber.class.getName());
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(String.valueOf(record.getMessage()));
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        Level previousLevel = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            return generation.get();
        } finally {
            logger.setLevel(previousLevel);
            logger.removeHandler(handler);
        }
    }

    // --- Bounded-cycle helper (CWE-674: a self-referential Map subclass resolves to a bounded $ref
    // cycle through Jackson's own recursive-type placeholder and the describer's inProgress guard, not
    // through unbounded recursion) ---

    /**
     * Runs {@code generation}, turning a {@link StackOverflowError} into an actionable, distinguishing
     * failure rather than letting it propagate as a raw JVM error — since the whole point of these
     * characterization tests is to fail loudly, not pass silently, if the placeholder-plus-inProgress-guard
     * mechanism that bounds a self-referential map's own recursion ever regresses.
     *
     * @param generation the generation action under test
     * @return the document {@code generation} returned
     */
    private static JsonNode assertNoStackOverflow(Supplier<JsonNode> generation) {
        try {
            return generation.get();
        } catch (StackOverflowError overflow) {
            return fail("generation overflowed the stack (StackOverflowError) instead of resolving the"
                    + " self-referential map through Jackson's own recursive-type placeholder and the"
                    + " describer's inProgress guard — the CWE-674 bound no longer holds;"
                    + " see ValuePositionRenderer.hasOverlayAnywhere and the describer's own"
                    + " cycle-closing $ref logic");
        }
    }

    // --- Override-profile helper ---

    private static JsonProfileCodec overrideProfile(Class<?> overriddenClass, JsonSchemaFragment fragment) {
        List<JsonSchemaTypeOverride> overrides = List.of(JsonSchemaTypeOverride.input(overriddenClass, fragment));
        return new Jackson2JsonProfileCodec() {
            @Override
            public JsonProfileId id() {
                return JsonProfileId.of("map-value-override");
            }

            @Override
            protected ObjectMapper mapper() {
                return new ObjectMapper();
            }

            @Override
            public List<JsonSchemaTypeOverride> jsonSchemaTypeOverrides() {
                return overrides;
            }
        };
    }

    // --- Fixtures: ordinary map property ---

    /** The ordinary-map-property type-use fixture. */
    static final class TypeUseHolder {

        /** The type-use-constrained map value under test. */
        public Map<String, @Size(max = 3) String> tags;
    }

    /** Two members of the same underlying Map type, one constrained, one not. */
    static final class TypeUseLeakageHolder {

        /** The type-use-constrained member. */
        public Map<String, @Size(max = 3) String> constrained;

        /** The unconstrained sibling of the same underlying Map<String, String> type. */
        public Map<String, String> plain;
    }

    /** A Map subclass carrying a type-use constraint on its own supertype's type argument. */
    static class Tags extends HashMap<String, @Size(max = 3) String> {}

    /** A body type describing {@link Tags} at a named property position. */
    static final class TagsHolder {

        /** The described property. */
        public Tags tags;
    }

    /** A further subclass with no type argument of its own: the overlay source must follow the chain. */
    static class A extends Tags {}

    // --- Fixtures: bean and optional values ---

    /** {@code Plain}'s own declared constraint, translated exactly as for a non-map position. */
    static final class Plain {

        /** The constraint a map's bean value type must still describe. */
        @Size(max = 3)
        public String name;
    }

    /** A Map<String, Bean> property. */
    static final class BeanHolder {

        /** The bean-valued map under test. */
        public Map<String, Plain> labels;
    }

    /** A Map<String, Optional<Bean>> property. */
    static final class OptionalBeanHolder {

        /** The Optional-bean-valued map under test. */
        public Map<String, Optional<Plain>> opts;
    }

    /** A Map<String, JsonNode> property: the unconstrained-value control. */
    static final class JsonNodeHolder {

        /** The opaque-valued map under test. */
        public Map<String, JsonNode> raw;
    }

    // --- Fixtures: refused value type ---

    /** A value type whose class-level deserializer override already fails router construction. */
    @JsonDeserialize(using = RefusedValue.Deserializer.class)
    static final class RefusedValue {

        /** A named member, so the type looks bean-like beside its own deserializer override. */
        public String name;

        static final class Deserializer extends StdDeserializer<RefusedValue> {
            Deserializer() {
                super(RefusedValue.class);
            }

            @Override
            public RefusedValue deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
                throw new UnsupportedOperationException("not exercised");
            }
        }
    }

    /** A map property whose value type is the refused type above. */
    static final class RefusedMapValueHolder {

        /** The map value position under test. */
        public Map<String, RefusedValue> values;
    }

    // --- Fixtures: member-level additionalProperties annotations (mirroring the eight hardened MCP goldens) ---

    /** Member-level Swagger additionalProperties = TRUE on a map-valued field. */
    static final class MemberLevelTrue {

        /** An ordinary property. */
        public String name;

        /** The annotated member. */
        @Schema(additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
        public Map<String, String> attributes = new LinkedHashMap<>();
    }

    /** Member-level Swagger additionalProperties = FALSE on a map-valued field. */
    static final class MemberLevelFalse {

        /** An ordinary property. */
        public String name;

        /** The annotated member. */
        @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
        public Map<String, String> attributes = new LinkedHashMap<>();
    }

    /** Getter-level Swagger additionalProperties = TRUE. */
    static final class GetterLevelTrue {

        private Map<String, String> attributes = new LinkedHashMap<>();

        /**
         * Returns the annotated map property.
         *
         * @return the attributes
         */
        @Schema(additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
        public Map<String, String> getAttributes() {
            return attributes;
        }

        /**
         * Sets the annotated map property.
         *
         * @param attributes the attributes
         */
        public void setAttributes(Map<String, String> attributes) {
            this.attributes = attributes;
        }
    }

    /** Getter-level Swagger additionalProperties = FALSE. */
    static final class GetterLevelFalse {

        private Map<String, String> attributes = new LinkedHashMap<>();

        /**
         * Returns the annotated map property.
         *
         * @return the attributes
         */
        @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
        public Map<String, String> getAttributes() {
            return attributes;
        }

        /**
         * Sets the annotated map property.
         *
         * @param attributes the attributes
         */
        public void setAttributes(Map<String, String> attributes) {
            this.attributes = attributes;
        }
    }

    /** The no-annotation control: identical shape, no Swagger annotation at all. */
    static final class NoAnnotationControl {

        /** An ordinary property. */
        public String name;

        /** The unannotated member. */
        public Map<String, String> attributes = new LinkedHashMap<>();
    }

    /** Nests {@link MemberLevelTrue} under a holder property, the "-nested" golden's own position. */
    static final class NestedHolderOfMemberLevelTrue {

        /** The nested shape. */
        public MemberLevelTrue nested;

        /** An ordinary property beside it. */
        public String label;
    }

    /** Nests {@link MemberLevelFalse} under a holder property. */
    static final class NestedHolderOfMemberLevelFalse {

        /** The nested shape. */
        public MemberLevelFalse nested;

        /** An ordinary property beside it. */
        public String label;
    }

    /** Nests {@link GetterLevelTrue} under a holder property. */
    static final class NestedHolderOfGetterLevelTrue {

        /** The nested shape. */
        public GetterLevelTrue nested;

        /** An ordinary property beside it. */
        public String label;
    }

    /** Nests {@link GetterLevelFalse} under a holder property. */
    static final class NestedHolderOfGetterLevelFalse {

        /** The nested shape. */
        public GetterLevelFalse nested;

        /** An ordinary property beside it. */
        public String label;
    }

    /** A bean (non-Map) value type carrying a class-level FALSE: the sensitivity control. */
    @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
    static final class ClosedBean {

        /** An ordinary property. */
        public String name;
    }

    /** Holds the closed bean at a nested position. */
    static final class ClosedBeanHolder {

        /** The nested closed bean. */
        public ClosedBean detail;
    }

    // --- Fixtures: nested map extras ---

    /** An any-setter whose extras value is itself a nested, type-use-constrained map. */
    static final class NestedMapExtrasHolder {

        /** An ordinary property. */
        public String name;

        /** The any-setter's backing storage: a nested map value. */
        @JsonAnySetter
        public Map<String, Map<String, @Size(max = 3) String>> extras = new LinkedHashMap<>();
    }

    /** A plain, non-nested any-setter extras value: the sensitivity control. */
    static final class PlainMapExtrasHolder {

        /** An ordinary property. */
        public String name;

        /** The any-setter's backing storage: a plain, non-nested map value. */
        @JsonAnySetter
        public Map<String, String> extras = new LinkedHashMap<>();
    }

    // --- Fixtures: a reordered Map subclass's own value slot ---

    /**
     * A map subclass whose own type parameters are written value-first ({@code V, K}), while its
     * supertype binds them key-first ({@code LinkedHashMap<K, V>}) — the same shape {@link
     * AnySetterMapSubclassValueTypeTest.Reversed} exercises without annotations. The value slot ({@code
     * V}) sits at index 0 of this class's own written type arguments; index 1 is the key slot.
     *
     * @param <V> the value type, written first
     * @param <K> the key type, written second
     */
    static class Reordered<V, K> extends LinkedHashMap<K, V> {}

    /** A named property whose value-slot (index 0) type argument carries the type-use constraint. */
    static final class ReorderedByNumberHolder {

        /** The value slot (String, index 0) is constrained; the key slot (Integer) is not. */
        public Reordered<@Size(max = 3) String, Integer> byNumber;
    }

    /** A named property whose key-slot (index 1) type argument carries the type-use constraint. */
    static final class ReorderedByLabelHolder {

        /** The key slot (Integer, index 1) is constrained; the value slot (String) is not. */
        public Reordered<String, @Size(max = 3) Integer> byLabel;
    }

    /** An any-setter whose value-slot (index 0) type argument carries the type-use constraint. */
    static final class ReorderedAnySetterByNumberHolder {

        /** An ordinary property. */
        public String name;

        /** The any-setter's backing storage: the value slot (index 0) is constrained. */
        @JsonAnySetter
        public Reordered<@Size(max = 3) String, Integer> extras = new Reordered<>();
    }

    /** An any-setter whose key-slot (index 1) type argument carries the type-use constraint. */
    static final class ReorderedAnySetterByLabelHolder {

        /** An ordinary property. */
        public String name;

        /** The any-setter's backing storage: the key slot (index 1) is constrained. */
        @JsonAnySetter
        public Reordered<String, @Size(max = 3) Integer> extras = new Reordered<>();
    }

    /**
     * A further subclass binding {@link Reordered}'s own value slot at the intermediate supertype
     * level: the overlay source is this class's own {@code getAnnotatedSuperclass()}, {@code
     * Reordered<@Size(max = 3) String, Integer>}, whose value slot (V) sits at index 0.
     */
    static class ReorderedTags extends Reordered<@Size(max = 3) String, Integer> {}

    /** A body type describing {@link ReorderedTags} at a named property position. */
    static final class ReorderedTagsHolder {

        /** The described property. */
        public ReorderedTags byNumber;
    }

    /** The enum key of {@link EnumMapHolder}. */
    enum Tier {
        LOW,
        HIGH
    }

    /** An {@code EnumMap} property beside the {@code Map} property it binds as. */
    static final class EnumMapHolder {

        /** The EnumMap under test. */
        public EnumMap<Tier, Integer> byTier;

        /** The equivalent Map. */
        public Map<Tier, Integer> plainByTier;

        /** An EnumMap whose value carries a type-use constraint. */
        public EnumMap<Tier, @Size(max = 3) String> constrainedByTier;

        /** The equivalent constrained Map. */
        public Map<Tier, @Size(max = 3) String> constrainedPlainByTier;

        /** EnumMaps as collection items. */
        public List<EnumMap<Tier, Integer>> items;

        /** The equivalent Map items. */
        public List<Map<Tier, Integer>> plainItems;

        /** An EnumMap as a map value. */
        public Map<String, EnumMap<Tier, Integer>> nested;

        /** The equivalent nested Map. */
        public Map<String, Map<Tier, Integer>> plainNested;
    }
}
