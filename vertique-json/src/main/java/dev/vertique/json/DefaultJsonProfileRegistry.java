// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileConfigurationException;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.JsonProfileRegistry;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * INTERNAL framework seam — profile-runtime collaborator consumed by sibling framework modules;
 * not an application contract and outside the maturity promise. An application uses the profile
 * ids, the configuration keys, and the extension point this module documents, and reaches the
 * registry through {@link dev.vertique.core.json.JsonProfileRegistry}.
 *
 * <p>Default {@link JsonProfileRegistry} that validates the discovered profiles at construction
 * time and exposes constant-time, immutable resolution thereafter.
 *
 * <p>Construction order (all validation is eager, in the {@code @Inject} ctor):
 *
 * <ol>
 *   <li>The built-in {@code system} profile ({@link SystemJsonProfileCodec}) is seeded
 *       <strong>separately</strong> from the application set. It is run through the structural
 *       round-trip probe and checked for Jackson default typing, because its mapper is a copy of
 *       Vert.x's {@code DatabindCodec.mapper()} carrying the baseline recipe and that process-global
 *       mapper could have been mutated before the copy.
 *   <li>The built-in {@code vertique} profile ({@link VertiqueJsonProfileCodec}) is likewise seeded
 *       <strong>separately</strong>, probed and checked for default typing. Its opinionated mapper
 *       applies {@code NON_NULL} inclusion, which the probe accepts because its payload carries no
 *       null-valued field.
 *   <li>The built-in {@code vertique-strict} profile ({@link VertiqueStrictJsonProfileCodec}) is
 *       likewise seeded <strong>separately</strong>, probed and checked for default typing. It
 *       inherits the same {@code NON_NULL} inclusion and additionally requires the string wire form
 *       for {@code BigDecimal}, which the probe payload does not contain.
 *   <li>Each application-contributed profile is validated, in this order and <strong>before</strong>
 *       the probe runs: the retired {@code vertx} id is rejected naming the rename to {@code system}
 *       (it is a <em>retired reserved</em> id and cannot be re-registered); an id equal to one of the
 *       reserved built-in ids ({@link SystemJsonProfileCodec#ID},
 *       {@link VertiqueJsonProfileCodec#ID}, {@link VertiqueStrictJsonProfileCodec#ID}) or starting with the reserved
 *       {@code vertique-protocol-} prefix is rejected;
 *       a mapper with Jackson <em>default typing</em> active is
 *       rejected (every profile role binds untrusted input); a duplicate application id is rejected;
 * only then is the mapper run through the structural round-trip probe.
 * </ol>
 *
 * <p>The resulting {@link JsonProfileId}-keyed map is immutable; lookups are {@code O(1)}.
 * Resolving an unknown id throws {@link JsonProfileConfigurationException} with a
 * message listing every discovered id; resolving the retired {@code vertx} id names
 * the rename instead.
 */
@Singleton
public final class DefaultJsonProfileRegistry implements JsonProfileRegistry {

    /** The retired reserved id that {@link JsonProfileId#SYSTEM} replaced. */
    private static final JsonProfileId RETIRED_VERTX_ID = JsonProfileId.of("vertx");

    /** Message naming the rename, used for every rejection of the retired id. */
    private static final String RENAMED_MESSAGE =
            "the 'vertx' JSON profile was renamed 'system'; it is retired and cannot be selected or re-registered"
                    + " — configure 'system' instead (it is the same Vert.x mapper recipe, now with Optional and"
                    + " java.time support)";

    private final Map<JsonProfileId, JsonProfileCodec> profilesById;

    /**
     * Builds and validates the registry from the application-contributed profile set.
     *
     * @param applicationProfiles the application {@code @IntoSet} profiles (may be empty); the
     *     reserved {@code system}, {@code vertique} and {@code vertique-strict} profiles are never
     *     expected here and are seeded separately
     * @throws JsonProfileConfigurationException if an application profile uses the retired
     *     {@code vertx} id, the reserved {@code system}, {@code vertique} or
     *     {@code vertique-strict} id, or an id starting with the reserved {@code vertique-protocol-}
     *     prefix, exposes a mapper with Jackson default typing active, two application profiles share
     *     an id, or any mapper, built-in or not, fails the structural round-trip probe
     */
    @Inject
    public DefaultJsonProfileRegistry(Set<JsonProfileCodec> applicationProfiles) {
        Map<JsonProfileId, JsonProfileCodec> byId = new LinkedHashMap<>();

        // --- Seed the built-in system profile separately; it is probed and checked for default
        // typing: its mapper is a copy of the process-global mapper, which classpath libraries (or a
        // not-yet-retired customizer) could have mutated before the copy. ---
        JsonProfileCodec systemProfile = new SystemJsonProfileCodec();
        seedBuiltIn(byId, systemProfile);

        // --- Seed the built-in vertique profile separately; it is probed like every other mapper
        // (the probe payload carries no null field, so its NON_NULL inclusion is accepted). ---
        JsonProfileCodec vertiqueProfile = new VertiqueJsonProfileCodec();
        seedBuiltIn(byId, vertiqueProfile);

        // --- Seed the built-in vertique-strict profile separately; probed for the same reason, and its
        // BigDecimal properties, which the probe payload does not contain, require the string wire form. ---
        JsonProfileCodec vertiqueStrictProfile = new VertiqueStrictJsonProfileCodec();
        seedBuiltIn(byId, vertiqueStrictProfile);

        // --- Validate and register each application profile. Every guard runs BEFORE the probe, so a
        // rejected profile fails with its own diagnostic rather than an incidental probe failure. ---
        for (JsonProfileCodec profile : applicationProfiles) {
            JsonProfileId id = profile.id();
            if (!(profile instanceof Jackson2JsonProfileCodec)) {
                throw new JsonProfileConfigurationException("JSON profile '" + id.value()
                        + "' is not a Jackson2JsonProfileCodec; extend Jackson2JsonProfileCodec or use"
                        + " Jackson2JsonProfiles.of");
            }
            if (RETIRED_VERTX_ID.equals(id)) {
                throw new JsonProfileConfigurationException(RENAMED_MESSAGE);
            }
            if (SystemJsonProfileCodec.ID.equals(id)
                    || VertiqueJsonProfileCodec.ID.equals(id)
                    || VertiqueStrictJsonProfileCodec.ID.equals(id)) {
                throw new JsonProfileConfigurationException(
                        "application profiles must not override the reserved '" + id.value() + "' profile");
            }
            if (id.value().startsWith(ProtocolJsonProfiles.RESERVED_ID_PREFIX)) {
                throw new JsonProfileConfigurationException("application profile ids must not start with the reserved '"
                        + ProtocolJsonProfiles.RESERVED_ID_PREFIX + "' prefix");
            }
            if (hasDefaultTypingActive(Jackson2JsonProfileCodec.objectMapper(profile))) {
                throw new JsonProfileConfigurationException("JSON profile '" + id.value()
                        + "' activates Jackson default typing; every profile binds untrusted input, so default typing"
                        + " is not allowed — use annotation-driven @JsonTypeInfo instead");
            }
            if (byId.containsKey(id)) {
                throw new JsonProfileConfigurationException(
                        "duplicate JSON profile id '" + id.value() + "' among application profiles");
            }
            probe(id, Jackson2JsonProfileCodec.objectMapper(profile));
            byId.put(id, profile);
        }

        this.profilesById = Map.copyOf(byId);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The retired {@code vertx} id fails with a message naming the rename to {@code system}, so a
     * configuration carried over from before the rename fails at startup with the remedy in hand.
     *
     * @param id the profile id to resolve
     * @return the named profile
     * @throws JsonProfileConfigurationException if {@code id} is not registered
     */
    @Override
    public JsonProfileCodec profile(JsonProfileId id) {
        if (id == null) {
            throw new JsonProfileConfigurationException(
                    "JSON profile id must not be null. Known profiles: " + sortedIdValues());
        }
        if (RETIRED_VERTX_ID.equals(id)) {
            throw new JsonProfileConfigurationException(RENAMED_MESSAGE);
        }
        JsonProfileCodec profile = profilesById.get(id);
        if (profile == null) {
            throw new JsonProfileConfigurationException(
                    "Unknown JSON profile id '" + id.value() + "'. Known profiles: " + sortedIdValues());
        }
        return profile;
    }

    /**
     * {@inheritDoc}
     *
     * @return an immutable set of every registered profile id, including the {@code system},
     *     {@code vertique} and {@code vertique-strict} built-ins
     */
    @Override
    public Set<JsonProfileId> profileIds() {
        return profilesById.keySet();
    }

    // --- Application-profile guards ---

    /**
     * Seeds one built-in profile: runs the round-trip probe, then refuses it when its mapper carries
     * Jackson default typing. The {@code system} recipe copies the process-global mapper, so the
     * default-typing rule is enforced on every profile role.
     */
    private static void seedBuiltIn(Map<JsonProfileId, JsonProfileCodec> byId, JsonProfileCodec builtIn) {
        probe(builtIn.id(), Jackson2JsonProfileCodec.objectMapper(builtIn));
        if (hasDefaultTypingActive(Jackson2JsonProfileCodec.objectMapper(builtIn))) {
            throw new JsonProfileConfigurationException(
                    "built-in JSON profile '" + builtIn.id().value()
                            + "' inherited Jackson default typing from the process mapper (DatabindCodec.mapper() was"
                            + " mutated before the registry was built); default typing is not allowed on any profile");
        }
        byId.put(builtIn.id(), builtIn);
    }

    /**
     * Reports whether Jackson polymorphic <em>default typing</em> is active on {@code mapper}.
     * Annotation-driven {@code @JsonTypeInfo} is unaffected — only a blanket
     * {@code activateDefaultTyping(...)} installs a default typer.
     *
     * @param mapper the profile mapper to inspect
     * @return {@code true} when the mapper resolves a default typer for an untyped base
     */
    private static boolean hasDefaultTypingActive(ObjectMapper mapper) {
        return mapper.getDeserializationConfig().getDefaultTyper(null) != null;
    }

    // --- Round-trip probe ---

    /**
     * Runs the structural round-trip probe for a profile mapper: serializes then
     * deserializes a representative {@link JsonObject} and {@link JsonArray} and requires structural
     * equality after decode. Any thrown exception, or a structural mismatch, is a probe failure.
     *
     * @param id the id of the profile being probed (named in the failure message)
     * @param mapper the profile mapper to probe
     * @throws JsonProfileConfigurationException if the probe round-trip throws or loses structure
     */
    private static void probe(JsonProfileId id, ObjectMapper mapper) {
        // No explicit null field: a mapper that omits nulls is applying a serialization-inclusion
        // policy, not corrupting structure, and NON_NULL inclusion is exactly what JacksonDefaults
        // applies. Probing a null-bearing payload would reject every application profile seeded the way
        // the module document sanctions.
        JsonObject objectSample = new JsonObject()
                .put("string", "value")
                .put("number", 42)
                .put("boolean", true)
                .put("nested", new JsonObject().put("inner", "x"))
                .put("array", new JsonArray().add(1).add("two"));
        JsonArray arraySample = new JsonArray().add("scalar").add(7).add(new JsonObject().put("k", "v"));

        try {
            JsonObject decodedObject = mapper.readValue(mapper.writeValueAsString(objectSample), JsonObject.class);
            JsonArray decodedArray = mapper.readValue(mapper.writeValueAsString(arraySample), JsonArray.class);
            if (!objectSample.equals(decodedObject) || !arraySample.equals(decodedArray)) {
                throw new JsonProfileConfigurationException("JSON profile '" + id.value()
                        + "' failed the round-trip probe: structure was not preserved across serialize/deserialize");
            }
        } catch (JsonProfileConfigurationException e) {
            throw e;
        } catch (Exception e) {
            throw new JsonProfileConfigurationException(
                    "JSON profile '" + id.value() + "' failed the round-trip probe", e);
        }
    }

    /**
     * Returns the sorted profile-id values as a bracketed list for inclusion in error messages.
     *
     * @return e.g. {@code [legacy-crm, payments-v1, system, vertique, vertique-strict]}
     */
    private String sortedIdValues() {
        return profilesById.keySet().stream()
                .map(JsonProfileId::value)
                .collect(Collectors.toCollection(TreeSet::new))
                .toString();
    }
}
