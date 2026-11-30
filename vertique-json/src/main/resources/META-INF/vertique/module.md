<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# JSON Module

> **Status:** Stable
> **Package:** `dev.vertique.json`
> **Artifact:** `vertique-json`
> **Depends on:** core

Runtime of the Vertique JSON mapper profile system: named, code-owned `ObjectMapper` configurations
that a framework boundary selects per resource method, REST client, or Kafka binding. The zero-config
default at every managed edge is the reserved `vertique` profile — the baseline recipe plus the
framework's opinions. The reserved `system` profile is a **copy** of Vert.x's `DatabindCodec.mapper()`
carrying just the baseline recipe, so it behaves like the stock Vert.x mapper for everything that
mapper could already handle, while adding `Optional` and `java.time` support; `system` is the
zero-config default installed as the process JSON codec, and is reachable at any managed edge by
explicit selection.

> **Renamed:** the reserved raw profile was called `vertx`; it is now `system`. The id `vertx` is
> retired — configuring it, or contributing an application profile under it, fails startup with a
> message naming the rename. Change `jsonProfile: vertx` to `jsonProfile: system`. This is not a pure
> rename in effect: see [the `system` recipe](#the-system-profile) for the one wire-shape delta.

The profile *contracts* (`JsonProfileId`, `JsonProfileCodec`, `JsonProfileRegistry`,
`JsonProfileConfigurationException`, `@JsonProfile`, `@KeyedBy`) live in `dev.vertique.core.json`, in
`dev.vertique:vertique-core`, so a boundary module can reference them without depending on this
artifact. This module supplies the registry, the three built-in profiles, the opinionated-defaults
helper, the opt-in strict serdes, the keyed-collection Jackson support, the Jackson-backed
wire-name projection every Jackson-bound transport hands to input processing, and the Dagger wiring.

---

## When To Use It

Install `dev.vertique:vertique-json` when the application needs a JSON wire shape other than Vert.x's
stock mapper — ISO-8601 `java.time`, JDK8 `Optional` support, or a strict input and exact-decimal posture — or
when it needs to contribute its own named mapper profile.

Most applications never add the dependency directly. The boundary modules
(`dev.vertique:vertique-rest-jaxrs`, `dev.vertique:vertique-rest-client`,
`dev.vertique:vertique-kafka-json`) install `JsonRuntimeModule` through their own Dagger modules,
`dev.vertique:vertique-config-core` depends on this artifact for keyed-collection config parsing, and
`dev.vertique:vertique-rest-websocket` depends on it for `JacksonFieldNameResolver` alone (it binds
messages through Vert.x's shared mapper and installs no profile registry).

---

## Core Concepts

### Profiles

A **profile** is an id paired with a fully configured `ObjectMapper`. The registry holds every
profile discovered at startup and resolves an id to its mapper in constant time. A profile mapper is
exposed exactly as supplied — never copied, wrapped, or mutated by the framework.

Three profiles are always registered:

| Id | Recipe | Wire posture |
|---|---|---|
| `system` | `JacksonDefaults.applySystem(DatabindCodec.mapper().copy())` | The baseline every other profile layers on. Byte-identical to the raw Vert.x mapper for every type that mapper already handled, **except `java.util.Date`/`Calendar`** (epoch millis → ISO-8601); `Optional` and `java.time` start working. Inherits Vert.x's `ALLOW_COMMENTS` and its `vertx.jackson.defaultRead*` stream-read limits. No inclusion, number, or enum opinion. The shared mapper itself is never exposed or mutated |
| `vertique` | `JacksonDefaults.applySystem(new ObjectMapper())` then `JacksonDefaults.applyOpinionated(mapper)` — i.e. `JacksonDefaults.apply(new ObjectMapper())` | The baseline recipe plus the opinions (see below); `BigDecimal` and `String` stay stock. Seeded from a **fresh** mapper, so unlike `system` it does **not** accept JSON comments |
| `vertique-strict` | `vertique` plus the strict overlay | Decimals as exact, bounded plain JSON numbers (typed and untyped); every JSON value binds only to a target of its own JSON type; finite numbers only, both ways; repeated keys rejected; no schema override |

All three ids are **reserved**: an application profile that claims one fails startup. So does the
retired `vertx` id, and so does any id starting with the reserved `vertique-protocol-` prefix, which
the framework's fixed protocol setups use (see Framework seams).

Each profile's mapper (read with `Jackson2JsonProfileCodec.objectMapper(profile)`) is **one stable instance** — the same reference on every call.

### Selecting a profile

A profile is selected by the `@JsonProfile` annotation, by a per-binding configuration value, or by a
default configuration key. Each boundary resolves the first non-blank tier and falls through to
`vertique`:

| Boundary | Precedence, highest first |
|---|---|
| JAX-RS request + response | method `@JsonProfile` → class `@JsonProfile` → `jaxrs.jsonProfile` → `json.jsonProfile` → `vertique` |
| REST client | explicit `objectMapper` → `restClient.<name>.jsonProfile` → builder `jsonProfile(...)` → interface `@JsonProfile` → `restClient.defaults.jsonProfile` → `json.jsonProfile` → `vertique` |
| Kafka consumer | `kafka.consumers.<n>.jsonProfile` → `@JsonProfile` on the `@KafkaListener` type / `KafkaConsumerBinding.jsonProfile(...)` → `kafka.jsonProfile` → `json.jsonProfile` → `vertique` |
| Kafka producer | `kafka.producers.<n>.methods.<m>.jsonProfile` → `kafka.producers.<n>.jsonProfile` → `@JsonProfile` on the `@KafkaProducer` type → `kafka.jsonProfile` → `json.jsonProfile` → `vertique` |

`json.jsonProfile` is the **global default tier** — the floor applied at every boundary when no
more-specific value is configured.

---

## Configuration

| Key | Type | Default | Description |
|---|---|---|---|
| `json.jsonProfile` | string | *(unset)* | Global default profile id for every JSON boundary. `null` or blank means the `vertique` profile at managed edges. An id that names no registered profile — including the retired `vertx` — fails startup. |
| `json.systemProfile` | string | *(unset)* | Profile installed as the **process JSON codec's** mapper, read through `JsonConfig.effectiveSystemProfile()` and consumed by the `CONFIGURE`-phase install step below. `null` or blank means the reserved `system` profile. An unknown id — including the retired `vertx` — fails the boot there. |

```json
{
  "json": {
    "jsonProfile": "vertique",
    "systemProfile": "system"
  }
}
```

`JsonConfig` carries both keys verbatim; the floors live in its accessors, which never return `null`
and never validate: `effectiveProfile()` floors at `vertique` and `effectiveSystemProfile()` floors at
`system`. The one-argument constructor is a convenience for `(jsonProfile, null)`.

Setting `json.jsonProfile` activates that profile as the global default everywhere. Per-boundary and
per-binding overrides remain fully operational. Any registered id is valid here — the three built-ins
and every application-contributed id alike.

The value is validated unconditionally during the `VALIDATE` startup phase, so a typo fails fast even
when every active binding overrides the global default, and even when no boundary has any active
bindings at all. Each boundary validates its own default key (`jaxrs.jsonProfile`,
`restClient.defaults.jsonProfile`, `kafka.jsonProfile`) the same way.

---

## The Process JSON Codec

Vert.x routes every `Json.encode`, `Json.decodeValue`, `new JsonObject(String|Buffer)`,
`JsonObject.encode()`, `mapTo` and `mapFrom` call through one process-wide codec. This module provides
that codec and registers it through `META-INF/services/io.vertx.core.spi.JsonFactory`; `vertique-core`
exposes it as `VertiqueJson`. This module also owns the startup step that decides which profile it runs.
An application without this module keeps Vert.x's own codec.

`JsonRuntimeModule` contributes a `CONFIGURE`-phase `ApplicationStartupStep` that resolves
`json.systemProfile` (floor: `system`) through the registry and installs that profile with
`VertiqueJson.install(profile)`. `CONFIGURE` is the first startup phase, so every later step,
validator and verticle already sees the installed codec. An application graph that does not include
`JsonRuntimeModule` never installs anything and keeps Vert.x's raw JSON behavior — where
`Json.encode(LocalDate.now())` still fails.

The step fails the boot with `JsonProfileConfigurationException`, naming the profile and the remedy,
when:

| Check | Failure |
|---|---|
| Unknown or retired id | `json.systemProfile` names no registered profile; the retired `vertx` id names the rename to `system`. |
| Codec ownership | Vert.x did not select the framework's codec, so installing a mapper would change nothing. The message names the actual `Json.CODEC` class and points at `META-INF/services` visibility (a shaded jar must merge service files) and competing `io.vertx.core.spi.JsonFactory` registrations. |
| Vert.x Jackson module | The profile's mapper does not register `VertxJsonSupport.module()`, so `JsonObject`, `JsonArray` and `Buffer` values would be bean-serialized instead of round-tripping. Build the mapper from the sanctioned seed. |
| Default typing | The profile's mapper activates Jackson default typing, which would let any payload the process decodes choose the type it instantiates. |

Anything about the selected profile that accepts **more** than the baseline `system` recipe is logged
at `WARN` before the install — `FAIL_ON_UNKNOWN_PROPERTIES` off, unknown-enum and case-insensitive-enum
leniency, case-insensitive property names, `FAIL_ON_TRAILING_TOKENS` off, parser-leniency features `system`
leaves off, and any stream-read limit weaker than Vert.x's. Those settings then apply to every payload the process decodes, including payloads that no
request-validation gate has seen.

Installation is keyed by profile id, so two applications booted in one JVM under the **same** effective
system profile both start (the second install swaps to its own equivalent instance and logs the swap at
`INFO`); a **different** id fails the second boot naming both ids.

**Selecting a non-default system profile changes the whole process.** With
`json.systemProfile: vertique`, every `Json.encode` in the process omits nulls, `JsonObject` parsing
binds JSON floats to `BigDecimal`, `JsonObject.encode()` drops explicit nulls, and the enum leniency of
that profile applies to every process-codec path. That reaches durable and cross-service formats —
correlation envelopes, workflow state, cache entries — so treat it as a wire-format decision.

---

## The `system` Profile

The reserved baseline, and the zero-config default for the process JSON codec (managed edges default
to `vertique` instead — see [Selecting a profile](#selecting-a-profile)). `JacksonDefaults.applySystem(mapper)`
applies its recipe; the `system` profile is exactly its output on `DatabindCodec.mapper().copy()`:

| # | Baseline behavior | Mechanism |
|---|---|---|
| 1 | `java.time` → ISO-8601, original offset/zone preserved | Register `JavaTimeModule`; disable `WRITE_DATES_AS_TIMESTAMPS`; disable `ADJUST_DATES_TO_CONTEXT_TIME_ZONE`; re-register Vert.x's Jackson module **last** so Vert.x's `Instant` serializer stays authoritative |
| 2 | JDK8 `Optional` / `OptionalInt` / `OptionalLong` / `OptionalDouble` → contained value, both directions | Register `Jdk8Module` **before** the Vert.x re-registration. `java.util.stream` types are **serialize-only** |
| 3 | Operator-tuned read limits survive | Copy the raw Vert.x factory's `StreamReadConstraints` (`vertx.jackson.defaultRead*`) onto the mapper's factory |
| 4 | Text after the JSON value is rejected | Enable `FAIL_ON_TRAILING_TOKENS`, so `{"a":1} junk` fails instead of parsing as `{"a":1}` |

That is the whole recipe: no inclusion, number, or enum opinion is applied. Everything the raw Vert.x
mapper already handled — `JsonObject`, `JsonArray`, `Buffer`, `byte[]`, `Instant`, plain POJOs
including their `null`-valued properties — serializes byte-identically under `system`.

The Vert.x module the recipe registers is `VertxJsonSupport.module()`, whose `JsonObject` and
`JsonArray` deserializers read a nested value as part of the enclosing read, so row 4 never rejects a
`JsonObject` or `JsonArray` member of a bound type (see [VertxJsonSupport](#vertxjsonsupport)).

**Behaviour change: trailing tokens are rejected.** Row 4 is read-side only. Vert.x's own
`Json.decodeValue` and `JsonObject` parsing already rejected text after the value, so they are
unchanged; the change reaches code that parses through the mapper itself. Because `vertique` and the
sanctioned application seed (`applySystem(new ObjectMapper())`) build on the same recipe, and because each
surface below decodes through a profile's neutral `decode`, which rejects content after the value whatever the
mapper's setting, every surface below rejects a value followed by junk (`{"a":1} junk`, or two values in one
body):

| Surface | Profile it decodes with |
|---|---|
| REST request bodies on the profiled path (a route on the fast path is parsed by the process codec, which already rejected trailing tokens) | the route's resolved profile (`vertique` unless selected otherwise) |
| REST client response bodies | the client's resolved profile |
| Kafka JSON serde (`JacksonKafkaDeserializer`) | the Kafka profile |
| Cache values (Caffeine and Redis stores) | the cache store's profile |
| WebSocket messages | `VertiqueJson.codec()`, the process codec's installed profile |

Delayed-job payloads are converted from a value already parsed from the job row, so they have no text tail to reject.

MCP is unaffected: its envelope codec already enabled the feature, and tool arguments bind from a parsed
tree. A payload that was accepted only because its tail was ignored is now rejected with the surface's
usual malformed-body failure (HTTP 400 on REST). Turning `FAIL_ON_TRAILING_TOKENS` off on a profile no longer
lets the surfaces in the table accept a tail, because their neutral decode rejects it regardless. It does
affect code that reads a profile's mapper directly, which follows the mapper's own setting: the Kafka routing
deserializer, which reads a routed listener's record as a tree; workflow state read for history; and the
correlation context decoded from durable message metadata, which only re-reads JSON the framework itself
encoded. The install step still logs `FAIL_ON_TRAILING_TOKENS is off` at
`WARN` for the process codec's profile.

**The one delta from the raw Vert.x mapper.** `java.util.Date` and `java.util.Calendar` move from
epoch millis to ISO-8601:

| Value | raw Vert.x mapper | `system` (and `vertique`) |
|---|---|---|
| `new Date(0L)` | `0` | `"1970-01-01T00:00:00.000+00:00"` |

Disabling `WRITE_DATES_AS_TIMESTAMPS` is what makes `java.time` render ISO-8601, and it reaches the
legacy date types too. Date support is the point of the recipe, so the delta is accepted and pinned by
a compatibility-matrix test. A consumer that must keep reading epoch millis is unaffected on the read
side — Jackson still accepts a numeric timestamp.

**Comment leniency is inherited.** Because `system` is a `copy()` of Vert.x's mapper, it keeps
`JsonParser.Feature.ALLOW_COMMENTS`, exactly as the raw mapper did. `vertique` is seeded from a fresh
`ObjectMapper` instead, so it still rejects JSON comments at the body-binding boundary.

**`system` is a snapshot, not the live shared mapper.** The copy is taken when the profile registry is
first constructed, before the install step points the process codec at it. Anything registered on `DatabindCodec.mapper()` before that moment is inherited;
anything after it is not — the shared mapper and `system` never share state. The registry refuses to
seed `system` when the copied mapper carries Jackson default typing, so a classpath library that
activated it on the shared mapper fails the boot instead of feeding a polymorphic mapper into every
profile role.

**Where `system` binds.** Through the registry (`Jackson2JsonProfileCodec.objectMapper(registry.profile(JsonProfileId.SYSTEM))`, the cache
stores, `@JsonProfile("system")` resolved by the registry) it is the recipe above. It is also the
zero-config **process JSON codec**: the install step above puts this profile's mapper behind every
`Json.*` and `JsonObject` operation, so `Optional` and `java.time` work there and `java.util.Date`
renders ISO-8601. Every managed edge — REST request body/response, rest-client, Kafka JSON, and MCP —
resolves its effective id, `system` included, through this same registry; none of them special-cases
the reserved id or reads `DatabindCodec.mapper()` directly. The managed-edge zero-config floor is
`vertique`, not `system`; reach `system` there by explicit selection at any tier. On the REST edges
the resolved mapper collapses to "no override" (the Vert.x fast path) exactly when it is the same
instance as the process codec's mapper — which an explicit `system` selection is, in a booted
application under the defaults — so `Optional`/`java.time` work and `java.util.Date` renders ISO-8601
at those edges too.

## The `vertique` Profile

Opt in by selecting `vertique` at any tier above. `JacksonDefaults.apply(mapper)` is exactly
`applySystem(mapper)` followed by `applyOpinionated(mapper)`, and the `vertique` profile is exactly its
output on a fresh `ObjectMapper`. Rows 1–2 below come from the baseline half, rows 3–6 from the
opinionated half:

| # | Default | Mechanism |
|---|---------|-----------|
| 1 | `java.time` → ISO-8601, original offset/zone preserved | Register `JavaTimeModule`; disable `WRITE_DATES_AS_TIMESTAMPS`; disable `ADJUST_DATES_TO_CONTEXT_TIME_ZONE`; re-register Vert.x's Jackson module **last** so Vert.x's `Instant` serializer stays authoritative |
| 2 | JDK8 `Optional` / `OptionalInt` / `OptionalLong` / `OptionalDouble` → contained value, both directions | Register `Jdk8Module` **before** the Vert.x re-registration. `java.util.stream` types are **serialize-only** — a `Stream` field writes as a JSON array; deserialization is deliberately not provided, because a stream is one-shot |
| 3 | Empty optionals omitted from serialized bean/record properties | Per-type `configOverride(...).setInclude(NON_ABSENT)` on all four `Optional*` types, with the value-inclusion slot left at `USE_DEFAULTS` so the mapper-wide `NON_NULL` still governs contained values |
| 4 | Unknown enum string → `@JsonEnumDefaultValue` constant | Enable `READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE`; an enum without that annotation still rejects unknown values |
| 5 | Decimal JSON numbers → `BigDecimal` | Enable `USE_BIG_DECIMAL_FOR_FLOATS` |
| 6 | Null-valued fields omitted on serialization | `setSerializationInclusion(NON_NULL)` |

`BigDecimal` serialization stays at Jackson's default (a JSON number) and `String` coercion is left
stock, so both round-trip through this profile with no wire-shape change.

`applyOpinionated` alone is rows 3–6; layer it on `applySystem` to get `vertique`'s configuration on a
mapper you seeded yourself.

### Invariants & Gotchas

`apply` mutates and returns the mapper it is given; the six defaults above plus the
`StreamReadConstraints` copy are its only persistent changes. It is safe to call on a mapper that already has Vert.x's Jackson module registered — the
Vert.x serializers still end up authoritative.

Empty-optional **omission** is narrowed to bean and record *properties*:

- an empty optional held in a bean or record property is **omitted** from the output;
- a **root-level** empty optional serializes as JSON `null` — there is no property to omit;
- an empty optional **inside a collection or as a map value** serializes as a `null` element or
  value; element inclusion is not governed by the property-level override;
- a **missing** JSON property binds to `Optional.empty()` only through creator/record binding. On a
  mutable POJO an unset setter or field is left at its Java `null` default. An **explicit** JSON
  `null` binds to `Optional.empty()` on both shapes;
- an explicit `@JsonInclude` on a property **wins** over the override — `@JsonInclude(ALWAYS)` makes
  an empty optional serialize as JSON `null`.

---

## The `vertique-strict` Profile

`vertique-strict` is the `vertique` defaults plus strict input rules and exact, bounded decimal numbers.
Select it the same way — `@JsonProfile("vertique-strict")`, a per-binding value, or `json.jsonProfile`.

**Wire contract.**

| Target | Written as | Read from |
|---|---|---|
| Typed `BigDecimal` property | Plain JSON number with its scale (`12.50`, `0.1000`; `1E+3` writes `1000`), never scientific notation | JSON number only — a JSON string raises `MismatchedInputException` |
| Untyped decimal (`Object`, `Serializable`, `Comparable`, `Map<String, Object>`, `List<Object>`, `JsonObject`, `JsonArray`) | Plain JSON number | JSON number, bound as an exact `BigDecimal` with the scale of its text (`0.1000` keeps scale 4) |
| JSON tree (`JsonNode`, `ObjectNode`, `ArrayNode`) | Plain JSON number | JSON number as a decimal node; trailing zeros are kept |
| `Number`, `BigInteger` property | JSON number | JSON number only — a JSON string raises `MismatchedInputException` |
| `Map<BigDecimal, ?>` key | The bounded plain form of at most 100 characters (`"0.0000001"`, not `"1E-7"`) | The same bounded grammar (`-?[0-9]+(\.[0-9]+)?`), so the profile always reads back its own keys |
| `String` property | Unchanged | `VALUE_STRING` only — a JSON number or boolean fails instead of becoming `"42"` / `"true"` |
| Integer position (`int`, `long`, `short`, `byte`, their wrappers, `BigInteger`, `int[]`, `long[]`, `short[]`, `OptionalInt`, `OptionalLong`, `AtomicInteger`, `AtomicLong`) | JSON number | JSON number only; an integral float such as `1.0` binds, a non-zero fraction (`1.5`) or a value outside the target's range is refused |
| `double`, `float`, their wrappers, `double[]`, `float[]`, `OptionalDouble` | Finite JSON number; NaN and infinities fail to write | Finite JSON number only; `"NaN"`, `"Infinity"`, `"-Infinity"` and a number not finite in the target (`1e400` into `double`, `1e39` into `float`) are refused |
| `boolean`, `Boolean`, `boolean[]` | JSON boolean | `true` or `false` only |
| `char`, `Character` | One-character JSON string | One-character JSON string only |
| Enum | Name as a JSON string | JSON string only — a number (ordinal) is refused |
| Date-time (`Instant`, `LocalDate`, `LocalDateTime`, `LocalTime`, `OffsetDateTime`, `OffsetTime`, `ZonedDateTime`, `java.util.Date`) | ISO-8601 JSON string | JSON string; a number or boolean is refused. `Duration` and `Period` keep their numeric form |

Decimals are exact in every target: `USE_BIG_DECIMAL_FOR_FLOATS` stays enabled and
`JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES` is disabled, so a decimal relayed through an untyped
target or a tree keeps its digits and its scale. Numerical equality always survives a round trip; a
negative-scale value (`1E+3`) is written in expanded plain form and re-reads with scale 0.

**One decimal bound: 1,000.** On read, a numeric token longer than 1,000 characters is refused (the
profile keeps the operator's `vertx.jackson.defaultRead*` limits and lowers `maxNumberLength` to at
most 1,000), and a decimal whose scale magnitude exceeds 1,000 (`1e-1001`, `1e1001`) is refused on every
target that can hold one, chosen by what the target can hold: `BigDecimal`, `BigInteger`, `Number`,
`Object`, `Serializable`, `Comparable`, the JSON tree types, `JsonObject` and `JsonArray`, also inside an
`Optional`, an array, a collection or a map, and at any depth. Values inside the bound are accepted:
`1e-999` into a decimal target, and the integral `12e999` into any target including `BigInteger`. On
write, a `BigDecimal` whose scale magnitude exceeds 1,000, or whose plain form would exceed 1,000
characters, is refused with a `JsonMappingException` before its plain form is built, so the profile
reads back every decimal it writes. The read side checks no plain-form length, so a value such as
`1e-999` is accepted on read but refused on write. Read rejections are `StreamConstraintsException`, or
`MismatchedInputException` for a wrong token.

Untyped targets are read through a JSON tree and converted with an explicit stack, so an untyped read
does not recurse with nesting depth; the tree and Vert.x JSON targets are checked by an iterative walk.

**A JSON value binds only to a target of its own JSON type.** Scalar coercion is off
(`MapperFeature.ALLOW_COERCION_OF_SCALARS` disabled, `DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS`
enabled). These forms are refused, in a property, an array or collection element, a map value, an
optional and an atomic number:

- a JSON string into a number or boolean target — `"5"`, `"true"`, `""`;
- a JSON boolean into a number, string (`String` or `CharSequence`), character or date-time target;
- a JSON number into a boolean, enum, string, character or date-time target — including an enum ordinal and
  an epoch number into an `Instant` or `Date`;
- a JSON number with a non-zero fraction, or outside the target's range, into an integer target — `1.5`,
  `3000000000` into `int`, `40000` into `short`, `128` into `byte` (exact conversion, so `byte` takes
  -128 to 127 only);
- an explicit `null` into a primitive (`int`, `long`, `short`, `byte`, `double`, `float`, `boolean`, `char`)
  or into a primitive array element.

A document that omits a primitive property still binds it to its default (`0`, `false`), and a `null`
into a wrapper, a `String`, an enum or a date-time target still binds `null`. A JSON string still binds
into a string (`String` or `CharSequence`), enum (by name), character, date-time, UUID or other text-shaped target, and a property
carrying [`@DecimalString`](#decimalstring) still reads its decimal from a JSON string. Every refusal is
a `MismatchedInputException` whose message names the JSON token kind and the target type, never the
value, and carries no cause; this applies as well to a string a date-time or enum target does not accept.

**Finite numbers only, in both directions.** On read, the floating-point targets above take a finite JSON
number only, and the tree, untyped and `JsonObject`/`JsonArray` reads refuse a non-finite node; bare
`NaN` and `Infinity` tokens are parse errors. On write, every generator of this profile refuses a
non-finite `double` or `float` from any position — a field, an array (including `double[]`), a
collection, a map, an untyped value, a tree node, a `JsonObject` or `JsonArray` — with a
`JsonProcessingException` whose message names the rule and not the value. Installed as the process
codec, this makes `Json.encode` and `JsonObject#encode` of a NaN fail with an `EncodeException`.

**Keeping decimals as strings.** Clients of a `vertique-strict` endpoint receive decimals as JSON
numbers and must send numbers. A property that must keep the bounded string form carries
[`@DecimalString`](#decimalstring): it wins over this profile's type-level `BigDecimal` serdes, so it is
written and read as a plain-decimal string of at most 100 characters while its unannotated siblings are
numbers.

**A repeated identical key is a parse error.** This profile's mapper enables
`JsonParser.Feature.STRICT_DUPLICATE_DETECTION`; `system` and `vertique` are unchanged and keep the
last value. Because a REST route parses raw body bytes with its effective profile's mapper, a route
under `vertique-strict` answers 400 to `{"quantity":1,"quantity":2}` before the resource runs. Where
that mapper is also the installed process codec — an application setting
`json.systemProfile: vertique-strict` — the binder swallows the parse rejection and binds the raw
buffer instead, and under `web-validation` with a synthesized body schema the gate then refuses that
buffer, so the client still receives a 400 but its detail names an internal buffer class rather than
the repeated key. Installing this profile as the process codec also makes that codec's delegated
decode methods — `new JsonObject(String)` and `new JsonObject(Buffer)`, and `Json.decodeValue` in
its buffer, string, and typed forms — reject a repeated key anywhere in the process, while the
streaming `Json.CODEC.fromString(String)` and `Json.CODEC.fromBuffer(Buffer)` overloads and the
static `DatabindCodec` parser helpers keep accepting it, exactly the exclusion that codec's own
contract documents. The MCP envelope codec already rejects a repeated key under every profile.

The same feature is the signal the schema generator reads to decide how several `@JsonAlias`
spellings of one property are described: under this profile a body carrying a property under two
spellings is rejected by the gate, while under `system` and `vertique` it is accepted. No separate
flag or configuration key selects that; a mapper is strict or it is not. The binder itself accepts
several spellings under every profile, because two different key names are not a repeated key.

**No schema override.** `vertique-strict` declares no entry from
`JsonProfileCodec#jsonSchemaTypeOverrides()`, like the `system` and `vertique` built-in profiles, so a
`BigDecimal` is described as a JSON number.

### Invariants & Gotchas

**Untyped decimals are exact.** A decimal read into `Object`, `Map<String, Object>`, `JsonObject` or a
tree binds as `BigDecimal` and is written back as the same plain number, so relayed documents keep both
their wire shape and their precision. Code that casts an untyped decimal to `Double` must read it as
`Number` or `BigDecimal` instead.

**Tree nodes write through the generator.** The mapper enables plain `BigDecimal` output on its
generator, so a decimal node is written in plain form like a typed value, and the generator holds it
to the same write bound: a scale magnitude of at most 1,000 and a plain form of at most 1,000
characters. A refusal names the bound with the offending scale and the computed plain length, never the value.

**Coercion-dependent clients break.** A client that sent quoted numbers, quoted booleans, enum ordinals,
epoch numbers for date-times, fractional values for integers or `null` for primitives to a
`vertique-strict` endpoint now receives a 400 (REST) or an invalid-arguments tool error result (MCP). A service that
holds a NaN or an infinity in a response body now fails to write it; replace it with `null` or a
domain value before writing.

**Rejection messages never echo the submitted value.** Every bound violation this profile raises —
value or key, read or write — names only the bound (and, for a map key, the offending length, scale, or
precision). The one boundary outside the profile's control is Jackson's own `WRAP_EXCEPTIONS`
reference-chain wrapping, which appends a rejected map key's `toString()` form to the mapping
exception's message. In this framework that message reaches logs only; the REST response body is
replaced with a fixed fallback.

**Request-body validation follows this profile's wire shape.** The default `web-validation`
strategy synthesizes every route's request-body schema through that route's effective JSON profile.
Because this profile declares no override, a `BigDecimal` property on a `vertique-strict` route is typed
as a JSON number, exactly as under the other built-in profiles, and a `@Schema(implementation = ...)`
redirect applies as on any route whose profile declares no override for the type.

The build-time spec generator in `dev.vertique:vertique-rest-openapi-plugin` is a different
generator with different annotation support; the runtime body-schema synthesizer described here is
the one the `web-validation` gate enforces.

---

## Key Classes

### JacksonDefaults

Configures any `ObjectMapper`, in two composable halves.

| Method | What it applies |
|---|---|
| `applySystem(mapper)` | The **baseline** recipe: `Jdk8Module`, `JavaTimeModule`, ISO-8601 dates, Vert.x's Jackson module re-registered last, and the raw Vert.x factory's `StreamReadConstraints`. No opinions. |
| `applyOpinionated(mapper)` | The **opinions**: `NON_NULL` inclusion, `NON_ABSENT` for the four `Optional*` types, `USE_BIG_DECIMAL_FOR_FLOATS`, `READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE`. Registers no module. |
| `apply(mapper)` | `applySystem` then `applyOpinionated` — the definition of the `vertique` profile. |

Each mutates and returns the mapper it is given.

**The sanctioned seed for an application profile is `JacksonDefaults.applySystem(new ObjectMapper())`**,
then whatever the application needs. It gives the profile the baseline type support and the operator's
stream-read limits without inheriting any framework opinion. Do not seed a profile from
`DatabindCodec.mapper()` directly — that bypasses the baseline.

```java
// Baseline + the application's own posture.
ObjectMapper mapper = JacksonDefaults.applySystem(new ObjectMapper());
mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);

// Or: the vertique posture plus customizations.
ObjectMapper opinionated = JacksonDefaults.apply(new ObjectMapper());
```

### Jackson2JsonProfileCodec

The Jackson 2 implementation of `JsonProfileCodec` and the only one the registry and the process codec
accept. Subclass it and implement `protected ObjectMapper mapper()`, or use `Jackson2JsonProfiles.of`.

- The base calls `mapper()` once, on first use, and runs every operation and `unwrap` on that instance, so
  a subclass whose `mapper()` builds a new mapper per call still behaves as one profile.
- `encode`, `encodeToString`, `encodeTo`, `encodeToBytes`, `decode`, `convert` and `unwrap` are `final`.
  `decode` rejects content after the value whatever the mapper's own setting, and for an `Object` target
  returns a top-level `JsonObject` or `JsonArray`. `encodeTo` never closes or flushes the caller's stream, and an unchecked exception that stream throws propagates
  as the same instance, unwrapped, at any output size (so a byte cap reaches its caller); every other encoding
  failure is a `JsonCodecException`.
- The byte forms (`encodeToBytes`, `decode(byte[], Type)`) serve a caller that holds a `byte[]`: they
  produce or parse the array in place, and never modify the caller's array. The `Buffer` forms stream
  through the public `Buffer` API: `decode(Buffer, Type)` reads the buffer in chunks and `encode` writes
  into the `Buffer` it returns, so neither builds a full-size intermediate array. All forms give the same
  results, failures and messages.
- Failures throw `JsonCodecException` with a fixed message (`JSON encoding failed`, `JSON decoding
  failed`, `JSON conversion failed`) and the Jackson exception as the cause; the cause may quote the
  input, so never return it to a client.
- `Jackson2JsonProfileCodec.objectMapper(profile)` returns any profile's Jackson 2 mapper (the same
  instance on every call), or throws `JsonProfileConfigurationException` naming the id when it has none.
  Code that needs the process codec's mapper calls `objectMapper(VertiqueJson.codec())`.

### Jackson2JsonProfiles

Factory pairing an id with a mapper: `Jackson2JsonProfiles.of(JsonProfileId, ObjectMapper)`. Both
arguments must be non-null. The mapper is exposed as-is — the factory never copies or mutates it.

An overload additionally declares JSON Schema type overrides:
`Jackson2JsonProfiles.of(JsonProfileId, ObjectMapper, Collection<JsonSchemaTypeOverride>)`. All three
arguments must be non-null and the collection must not contain a `null` element; the collection is
defensively copied into an immutable list, so the caller's collection may be freely mutated after the
call returns, and the returned profile's `jsonSchemaTypeOverrides()` is unmodifiable and stable —
the same list instance on every call. The two-argument overload's behavior is unchanged: it declares
no overrides.

### VertxJsonSupport

`VertxJsonSupport.module()` returns a fresh Vert.x Jackson module. Register it on a custom profile
mapper so `JsonObject` and `JsonArray` round-trip with their values intact rather than binding to an
empty object. This helper exists so an application references a stable framework symbol instead of the
Vert.x class name directly.

The returned module is Vert.x's `VertxModule` (same Jackson module type id) with its `JsonObject` and
`JsonArray` deserializers replaced. Vert.x's own deserializers read the value as a new top-level
document, so under `FAIL_ON_TRAILING_TOKENS` the rest of the enclosing object counts as trailing
content and a `JsonObject` or `JsonArray` **member** of a bound type (`record Note(String title,
JsonObject meta)`) cannot bind any non-null value. The replacements read the value as part of the
enclosing read, so members bind under every built-in profile, and under an application profile that
registers this module, through `decode`, `convert`, `ObjectMapper.readValue` and `convertValue` alike.
Root-level values, `null`, number handling (`USE_BIG_DECIMAL_FOR_FLOATS`), wrong-shape errors and
serialization are unchanged. A mapper that registers Vert.x's `VertxModule` directly, rather than
through this helper or `JacksonDefaults.applySystem`, keeps Vert.x's deserializers and the limitation.

### Opt-in serdes

Three public serdes are available for an application-owned profile mapper. **None** is registered by
`JacksonDefaults` or the `vertique` profile. `vertique-strict` registers `StrictStringDeserializer` among
its own strict serdes and writes and reads `BigDecimal` as a plain number. Use `@DecimalString` to give one
property the string form, or register the pair on an application-owned mapper to give every `BigDecimal`
that form.

| Class | Behavior |
|---|---|
| `BigDecimalAsStringSerializer` | Writes `BigDecimal` as a quoted JSON string via `toPlainString()`, bounded to 100 characters; rejects an over-length value with a value-free `JsonMappingException` |
| `BigDecimalStrictStringDeserializer` | Accepts only a JSON string matching `-?[0-9]+(\.[0-9]+)?` of at most 100 characters; every other input raises `MismatchedInputException` without echoing the value (a wrong token names its type, a rejected string only its length) |
| `StrictStringDeserializer` | Rejects scalar→`String` (and `CharSequence`) coercion: only `VALUE_STRING` is accepted |

The two `BigDecimal` serdes are a **matched pair** — activating either alone produces an asymmetric
wire shape. The 100-character bound is deliberate: Jackson's `StreamReadConstraints` number limits do
not apply to string tokens, so a short exponent literal would otherwise select an enormous scale that
`toPlainString()` expands into gigabytes on the way out. Registering the pair changes the wire shape,
so clients must expect a string rather than a number.

```java
SimpleModule strict = new SimpleModule("payments-strict");
strict.addSerializer(BigDecimal.class, new BigDecimalAsStringSerializer());
strict.addDeserializer(BigDecimal.class, new BigDecimalStrictStringDeserializer());
strict.addDeserializer(String.class, new StrictStringDeserializer());
mapper.registerModule(strict);
```

### `@DecimalString`

`dev.vertique.json.DecimalString` marks a property whose `BigDecimal` values travel as bounded
plain-decimal strings: at most `DecimalString.MAX_LENGTH` (100) characters matching
`DecimalString.PLAIN_DECIMAL` (`-?[0-9]+(\.[0-9]+)?`); `ANCHORED_PLAIN_DECIMAL_PATTERN` is the same
grammar anchored for a schema `pattern`. It is an ordinary Jackson annotation: it works on any Jackson 2
mapper, nothing is registered, and Jackson's property-over-type precedence makes it win over a profile's
type-level `BigDecimal` serdes (`vertique-strict` included). Reading accepts only JSON strings; writing
refuses an over-length value before building any string.

- **Supported shapes.** `BigDecimal`, and one container level around it: `Optional<BigDecimal>`,
  `BigDecimal[]`, a `List`, `Set` or `Collection` of `BigDecimal` (subtypes such as `ArrayList`,
  `SortedSet` included), and a `Map` of any key type with `BigDecimal` values.
- **Not on an any-getter or any-setter.** `@JsonAnyGetter` and `@JsonAnySetter` members have no property of
  their own to render as a string, so the annotation on one fails when the mapper builds the serializer or
  deserializer, with the same bounded message naming the member.
- **Map keys are untouched.** They use Jackson's key handling, so a `BigDecimal` key keeps the mapper's key
  form.
- **Empty, null and absent values** follow Jackson's standard behaviour for the container.
- **Anything else fails.** A raw container, wildcard or type-variable element, a user subclass of a
  container, a nested container (`List<List<BigDecimal>>`, `BigDecimal[][]`, `Map<String, List<BigDecimal>>`),
  a `Map` with non-`BigDecimal` values or a type holding no `BigDecimal` fails when the mapper builds the
  property's serializer or deserializer, with a bounded message that names the property and quotes no value.

### Keyed-collection support (`dev.vertique.json.keyed`)

`KeyedCollectionModule` is a Jackson `SimpleModule` that deserializes a `@KeyedBy`-annotated
`List<T>` field, or `List<T>` builder setter method, from a keyed JSON object
(`{"orders": {…}, "refunds": {…}}`), injecting each entry key into the named identity property of the
element. The `@KeyedBy` annotation itself lives in
`dev.vertique.core.json`, in `dev.vertique:vertique-core`. Register the module on any mapper that must
bind keyed collections — `dev.vertique:vertique-config-core` does so automatically on the config
mapper, so typed config records need no application wiring:

```java
mapper.registerModule(new KeyedCollectionModule());
```

The annotated value itself must be a JSON object: a scalar or an array, including an empty array, is
rejected with a mapping failure that names the identity property and the JSON type, never the value; an empty
object binds to an empty list and JSON `null` to no value. Entry keys must be non-blank and entry values
must be JSON objects. If an element already declares the
identity property with a **different** value, a `ConfigurationException` is raised naming the entry key
and property — never the conflicting values; an equal value is accepted.

`KeyedCollectionDeserializer.injectKey(String key, JsonNode value, String identityProp,
Map<String, Object> fixedProps)` is public so a caller can apply the same injection and conflict rules
outside Jackson binding; it returns the prepared element node.

### JacksonFieldNameResolver

Projects the **wire** property names a body is keyed by onto the **Java** property names the
input-processing engine keys its per-field policies on. Implements
`dev.vertique.core.input.InputFieldNameResolver`.

Input processing (`@Canonicalize` / `@Sanitize`) resolves each field's declared chain by the Java
property name, while an intermediate parsed from the wire is keyed by whatever Jackson published —
`@JsonProperty("user_name")`, a `SNAKE_CASE` naming strategy, `@JsonNaming`, a mix-in, a
`@JsonAlias`, or a name an `AnnotationIntrospector` a registered module installed produced. Without
the projection, a policy declared on a renamed field silently never runs. The resolver lives here
because the projection is a pure function of the `ObjectMapper` that binds the body, so REST and
WebSocket share one implementation rather than each deriving their own. Because the contract is
declared in `vertique-core`, implementing it adds no dependency on `vertique-sanitization` —
this module never sees the processing engine.

```java
// The mapper that materializes the body decides the projection.
JacksonFieldNameResolver resolver = JacksonFieldNameResolver.forMapper(mapper);

// A resolved profile works as well: forProfile(profile) is the projection forMapper returns for that
// profile's Jackson 2 mapper (it fails with a JsonProfileConfigurationException when there is none).
JacksonFieldNameResolver.forProfile(profile);

// forRoute(null) means "no profile selected": the process codec's mapper, Jackson2JsonProfileCodec.objectMapper(VertiqueJson.codec()).
JacksonFieldNameResolver unprofiledRoute = JacksonFieldNameResolver.forRoute(null);

// Compose one owner type's projection at registration, never on the request path.
resolver.precompute(RenamedDto.class);

// In practice a transport does not call precompute itself. From its own module — which does depend
// on the engine — it hands the declared body or message type over, and the engine calls precompute
// once per owner type it may consult:
//     objectProcessor.precomputeFieldNameResolution(orderBodyType, resolver);

resolver.logicalName(RenamedDto.class, "user_name"); // -> "userName"
resolver.logicalName(RenamedDto.class, "unknown");   // -> "unknown" (the projection is total)
```

| Behavior | Contract |
|---|---|
| Source of names | `DeserializationConfig.introspect(JavaType)` — never an inference about how the mapper is configured |
| Primary vs alias | A primary name always claims its key; an alias fills only keys no primary claims — matching what Jackson itself binds |
| Colliding primary names | `ConfigurationException` naming the type, the wire name, and both Java properties |
| Two properties claiming one alias | `ConfigurationException` naming the type, the alias, and both Java properties. Jackson resolves such a collision in hash order while a projection built from `findProperties()` resolves it in declaration order, so the property whose policies are applied and the property Jackson binds could differ non-deterministically. An alias colliding with another property's *primary* name is **not** this case: the primary claims the key and the alias is silently unclaimed, exactly as Jackson binds it |
| Two Java fields Jackson merged | `ConfigurationException` naming the type, the published wire name, and both Java properties. For `class Dto { String a; @JsonProperty("a") String b; }` Jackson produces one property that publishes `a`'s implicit name while binding writes the field `b`, so only one property reaches the collision check above. Projecting the published name would apply `a`'s declared policies to a key written into `b`, and `a` is never bound at all |
| A case-insensitive mapper | With `MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES` enabled the projection is keyed by the `Locale.ROOT` case-folded wire name and folds each lookup the same way, so `SECRET` selects the policies of the property Jackson binds it to. The identity short circuit is never taken against such a mapper. Against an exact-match mapper a differently-cased key is returned unchanged, because Jackson does not bind it either |
| `@JsonUnwrapped` members | Reported through `promotedFields(Class)` and `promotedField(Class, String)`, keyed by the **wire** name the mapper binds — a promoted key is never added to the projection, so it can never shadow a same-named field of the enclosing type. A `prefix` or `suffix` is applied through Jackson's own `NameTransformer` and nested unwrapping chains them. Members reached through a getter or setter are promoted like field-backed ones. Claims on one key resolve as Jackson binds them: a bean's own property claims a key before anything unwrapped into it, at every depth, and within one level a primary name claims before an alias. An inner field's `@JsonAlias` is promoted through a bare unwrap only — Jackson does not apply a prefix or suffix to aliases. Two members at one depth claiming one key fail composition naming the owner being composed, because Jackson feeds both from the same value |
| Bound Java names | `boundJavaNames(Class)` returns the internal name of every property the mapper's deserialization introspection reports — the names Jackson derives from the fields, accessors and creator parameters it finds. A field reached only through an accessor of a different implicit name is not among them, nor is an ignored or transient field, which is what lets the engine refuse at startup a declared policy the mapper would never reach. It is `null` for a type the mapper binds outside its declaration view — a custom deserializer, a builder, or a delegating creator — so such a type is trusted rather than refused. That trust is a documented limitation for builders: a governed field a hand-written builder writes under a differently named method is not detected, and its policy silently never runs. Lombok's `@Builder @Jacksonized` names its methods after the fields and is unaffected; name builder methods after the fields they write. The detection reads the class's own `@JsonDeserialize(using = …)` only: a deserializer registered through a module or declared on the referencing field leaves the type enumerated from a declaration view Jackson does not use, so a governed field named differently from what the introspection reports is refused at startup rather than trusted. Declare the deserializer on the class `unroutableWireNames(Class)` names the keys bound only through a creator parameter with no linked field or setter and no declared field of the parameter's own name: `@JsonCreator Dto(@JsonProperty("street_name") String s)` binds `street_name` into a field Jackson cannot name. Name the parameter after the field (`@JsonProperty("streetName")`), or give the field the same `@JsonProperty` name so Jackson links the two under the field's own name. Record components are always linked. A key the owner ignores (`@JsonIgnoreProperties`) is never promoted, because Jackson drops it before any unwrapped member sees it |
| Polymorphic subtypes | `polymorphicSubtypes(Class)` is non-empty only for a type carrying `@JsonTypeInfo` (the annotation introspector reports a type resolver for it). It returns what the mapper's subtype resolver lists by type id — `@JsonSubTypes` entries and subtypes registered on the mapper — without the type itself, and reads class annotations only, so it never composes the property projection and cannot raise a property-name collision. The input-processing engine uses it to refuse a base whose subtype declares an input policy the base does not. Subtypes resolved only from a runtime type id are not listed, and neither are other ways of retargeting the bound class: `@JsonTypeInfo` on a field or parameter, a `defaultImpl` outside `@JsonSubTypes`, `@JsonDeserialize(as)` / `contentAs`, an abstract-type mapping on the mapper, or a custom type-id resolver |
| Unknown wire name | Returned unchanged — the projection is total and never throws for an unrecognized key |
| Caching | One `ClassValue`-cached projection per `(mapper, type)`; entries are collected with the DTO's classloader |
| When the projection is composed | `precompute(Class)` composes it for **one** owner type at registration. It is the `InputFieldNameResolver` SPI hook the input-processing engine calls — once per owner type it may pass to `logicalName` while processing a declared body or message type — from `InputObjectProcessor.precomputeFieldNameResolution(Type, InputFieldNameResolver)`. So `logicalName` neither introspects nor raises anything on the request path, and a name collision fails startup instead of failing every request that touches the type |
| Which types get composed | Decided by the engine, not by this module: the resolver composes exactly the class it is handed and walks no type graph of its own. See the `vertique-sanitization` reference for the owner set `precomputeFieldNameResolution` prepares and the shapes it cannot reach statically |
| Identity short circuit | When the *computed* projection maps every wire name onto itself, `logicalName` returns the wire name directly and no per-field lookup happens |

Nested types are covered, but that coverage is the engine's postcondition rather than this module's:
the engine consults the projection of the owner of every nested fragment, and it is
`precomputeFieldNameResolution` that enumerates those owners and calls `precompute` for each. A type
reached only through a shape the declared types do not name — a `Map`- or `Object`-typed field's
runtime value, or a `@JsonTypeInfo` subtype — is still composed lazily on first use, because no
static walk can name it.

Instances are immutable and safe for concurrent use from several event-loop threads. A mapper
selected for a mounted boundary is treated as immutable afterwards: an application that mutates a
process-global mapper must rebuild the router.

Boundaries that process a bare `String` (a query, header, path, or form parameter) use
`InputFieldNameResolver.IDENTITY` instead — there is no object whose fields could be renamed.

---

## Extension Points

### JsonProfileCodec

Contribute a profile by declaring an `@IntoSet JsonProfileCodec` binding in a Dagger `@Module`.

```java
@Module
abstract class PaymentsModule {

    @Provides
    @Singleton
    @IntoSet
    static JsonProfileCodec strictPaymentsProfile() {
        // Sanctioned seed: the baseline recipe on a fresh mapper (this also registers Vert.x's
        // JSON type support, so JsonObject and Buffer serialize correctly).
        ObjectMapper mapper = JacksonDefaults.applySystem(new ObjectMapper());
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
        return Jackson2JsonProfiles.of(JsonProfileId.of("strict-payments"), mapper);
    }
}
```

The profile must be a `Jackson2JsonProfileCodec` (built by `Jackson2JsonProfiles.of` or a subclass), its
id must not be `system`, `vertique`, `vertique-strict`, the retired `vertx`, or start with
`vertique-protocol-`, and its mapper must not
have Jackson default typing active — the registry rejects each of these at construction, naming the id.

Select it anywhere a profile id is accepted — `@JsonProfile("strict-payments")`, a per-binding config
value, or `json.jsonProfile`.

Consumer modules install `JsonRuntimeModule` via `@Module(includes = JsonRuntimeModule.class)`, so an
application using a REST, REST-client, or Kafka boundary does not add it to the component itself.

---

## Startup Validation

All profile validation happens eagerly, when the registry is first constructed. Every failure raises
`JsonProfileConfigurationException` and prevents the application from serving traffic.

| Check | Failure |
|---|---|
| Reserved id | An application profile claiming `system`, `vertique`, or `vertique-strict`, or an id starting with `vertique-protocol-`, is rejected. |
| Retired id | An application profile claiming `vertx` is rejected with a message naming the rename to `system`; so is a configured `vertx` id at any tier. |
| Default typing | An application profile whose mapper has `activateDefaultTyping(...)` active is rejected — every profile binds untrusted input. Annotation-driven `@JsonTypeInfo` stays allowed. |
| Uniqueness | Two application profiles sharing an id are rejected. |
| Round-trip probe | Every mapper — the three built-ins included — serializes and deserializes a representative `JsonObject`/`JsonArray` (nested object, nested array, string, number, boolean) and must preserve structure. The payload carries no null-valued field: omitting nulls is a serialization-inclusion policy, not structural corruption, and `NON_NULL` is exactly what `JacksonDefaults.applyOpinionated` sets. A profile seeded from `JacksonDefaults.apply` therefore passes, as this document promises. |
| Configured default | A non-blank `json.jsonProfile` (or a per-boundary default key) that names no registered profile is rejected during the `VALIDATE` phase. |

Resolving an unknown id at runtime throws `JsonProfileConfigurationException` with a message listing
every registered id.

The wire-name projection validates separately, at boundary registration rather than at registry
construction, and raises `ConfigurationException`. Its three rejections are in the
`JacksonFieldNameResolver` table above: two properties claiming one primary wire name, two
properties claiming one unclaimed alias, and two Java fields Jackson merged into a single property.

### Forcing validation without a JSON boundary

The registry is a Dagger `@Singleton`, so it is constructed on first access. An application with a
REST, REST-client, or Kafka boundary gets that access during startup automatically. An application
with **none** of those boundaries gets it from this module's `CONFIGURE`-phase install step, which
resolves the system profile through the registry. An application that drives startup by hand, without
the lifecycle runner, must force the access itself:

```java
@Override
public Future<Void> start() {
    AppComponent c = DaggerAppComponent.create();
    c.jsonProfileRegistry();          // force eager validation of profiles
    // ... deploy HttpVerticle, etc.
}
```

A validation failure then propagates out of `start()` and the verticle never becomes live.

---

## Module Dagger Bindings

`JsonRuntimeModule` provides:

| Binding | Notes |
|---|---|
| `Set<JsonProfileCodec>` | `@Multibinds` seed — the application-contributed profile set, possibly empty. The built-ins are not members. |
| `JsonProfileRegistry` | Bound to the validating default implementation. |
| `JsonConfig` | Parsed from the `json` config section through the injected `ConfigParser` — both `jsonProfile` and `systemProfile`. |
| `ApplicationStartupStep` (`@IntoSet`) | The `CONFIGURE`-phase step that installs the `json.systemProfile` profile's mapper as the process JSON codec's mapper. |
| `ComposeValidator` (`@IntoSet`) | The `json.jsonProfile` validator, forced during the `VALIDATE` phase. It delegates to `JsonProfileRegistry.validateConfigured(...)`, which owns every profile-id message, for `json.jsonProfile` and `json.systemProfile` alike, and then re-checks that the installed process codec's mapper has no Jackson default typing. |

---

### Framework seams

Three public types are named nowhere above because no application uses one:
`DefaultJsonProfileRegistry`, `JsonDefaultProfileValidator` and `VertiqueJsonFactory`. The factory is
public only because the `ServiceLoader` requires it; it hands Vert.x the module's package-private
process codec. They are public because
sibling framework modules reference them across package boundaries — the REST client and the two
cache stores resolve mappers through the registry, and the JAX-RS module composes its own
default-profile validator on top of the validator here. Their Javadoc marks them INTERNAL and they
sit outside this module's compatibility promise.

Two more types are INTERNAL and public only for sibling framework modules: `ProtocolJsonProfiles` and
`JsonReadLimits`. `ProtocolJsonProfiles` returns three fixed JSON setups for protocol endpoints
(`request(JsonReadLimits)`, `output()`, `result(JsonReadLimits)`) under the reserved ids
`vertique-protocol-request`, `vertique-protocol-output` and `vertique-protocol-result`. They register
nothing, no registry lists them and no process codec reaches them. `JsonReadLimits` carries the six read
limits (nesting depth, number length, string length, name length, document length, token count), each
required to be positive. Both sit outside this module's compatibility promise.

One more type is INTERNAL and sits outside this module's compatibility promise; it is public only
because sibling framework modules (`vertique-rest-jaxrs`, `vertique-workflow-engine`) use it.
`PropertyPath` and `InputFieldNameResolver`, which it reads, stay in `vertique-core`.

| Type | Shape |
|---|---|
| `JakartaPathPointers` | INTERNAL, in `dev.vertique.json`, may change without a deprecation cycle; not an application extension point. `static Resolver resolver(ObjectMapper mapper, @Nullable InputFieldNameResolver names)` opens a resolution session for one batch of violations (not thread-safe; its per-class lookups live only as long as the session); `Resolver.toPointer(PropertyPath path, @Nullable Type rootType, @Nullable Object document)` returns the RFC 6901 pointer of the deepest verified position, `""` for the root. A segment is emitted only when it is verified, otherwise the pointer stops at the deepest verified ancestor (shorter, never different): a property is named by its primary wire name from the mapper's deserialization introspection, and an unknown member or a member below a scalar, `Object` or unknown type ends the pointer; list and array positions are emitted per level (`/lists/0/1`, `/2/name` for a root list); a map entry, set member, or a position on anything but a list or array ends the pointer at that property, so no key text is ever emitted; `Optional` and other reference types are transparent; a recorded owner class is used only under flat type information on the declared type or on the holding property (`@JsonTypeInfo` with `PROPERTY`, `EXISTING_PROPERTY` or `EXTERNAL_PROPERTY` inclusion, or `Id.DEDUCTION`), when it is assignable to the declared base and the projection lists it among the base's subtypes or cannot enumerate them — an assignable runtime class the projection does not list (or a failed subtype lookup) stops the pointer at the property holding the value, because such a subtype may rename even inherited members; flat type information with no recorded runtime class (always the case for a path string, and so for the path-string entry point below) stops the pointer at the holding property too, since the mapper may have bound any subtype; a recorded class outside the declared hierarchy, or a type without type information, keeps the declared type's names; a value under `WRAPPER_OBJECT` or `WRAPPER_ARRAY` type information, `@JsonIdentityInfo`, a mapper-wide default typer, or (when the mapper enables `UNWRAP_SINGLE_VALUE_ARRAYS`) any bean below the root — and the root bean itself unless a document is checked to hold an object there — stops the pointer at the property holding it (`""` at the root), and a list of such values at the list (`/pets`); names are escaped `~` → `~0` then `/` → `~1` with no percent-encoding, so an empty wire name gives `/`. A property is emitted only when the mapper writes it through a setter or a creator parameter (record components included), or through a field when the document holds a declared spelling of it; a read-only, getter-only or ignored property, a name the class (`@JsonIgnoreProperties`, detected through the annotation introspector and config overrides) or the holding property ignores, a member whose type the mapper ignores (`@JsonIgnoreType` or an ignored-type config override), a `@JsonBackReference` member, the `@JsonAnySetter` member and a `@JsonUnwrapped` member stop the pointer at their bean. A bean bound outside its reported properties — a class-level custom deserializer or converter, a builder (Lombok `@Jacksonized` included), a delegating creator, `@JsonFormat(shape = ARRAY)` on the class or in a config override — stops the pointer at the property holding it (`""` at the root), as does a bean with a single-argument constructor or factory that is not its properties creator unless the document holds an object there (so single-component records resolve). A property bound through `@JsonDeserialize(using / contentUsing / converter / contentConverter / as / contentAs)` or `@JsonFormat(shape = ARRAY)` is emitted and ends the pointer; `JsonNode`, `Map` and `Object` properties are never descended. A list or array that skips null elements (`contentNulls = SKIP` from the default setter info, a config override or `@JsonSetter`) or accepts a single value as an array (`ACCEPT_SINGLE_VALUE_AS_ARRAY` on the mapper, in a config override of the sequence type or of `Collection`, or in the property's `@JsonFormat`) gets no index, and neither does a list or array whose own type carries a class-level custom deserializer or converter, which may rebuild the elements in another order: `{"items":[null,{"name":""}]}` gives `/items`. The checks use public Jackson introspection only and are memoized per session; a deserializer installed by a registered Jackson module is not detected. The class-level check is the one `JacksonFieldNameResolver` uses for `boundJavaNames` (one package-private rule shared by both). Without `names` (mapper-only) the document is ignored, so field-only properties and beans with a scalar creator stop the pointer; with the route's projection a property must also be among its bound Java names and must not be one the projection promotes members out of; a failing projection stops the pointer and is remembered for the session. With the projection and a `document` (the bound body as `JsonObject`, `JsonArray`, `Map`, `List` or scalar) every step is checked against it: a member is looked up only inside an object the document holds there (a position holding `null`, a scalar or an array stops the pointer at that position: `{"owner":null}` → `/owner`); exactly one document key that is a declared spelling of the property (primary name or alias, case-folded when the mapper folds case) and maps back to it is emitted as sent (`/zip`, `/ZipCode`), two or more stop at the parent, and no other key — a Java name on a renaming route, a map key, an undeclared member — is ever emitted; when the bean matches member names with a case rule other than the mapper's (`@JsonFormat(with/without = ACCEPT_CASE_INSENSITIVE_PROPERTIES)` on its class, in its config override or on the holding property), or the mapper matches case-insensitively and its locale lower-cases a key or declared spelling differently from `Locale.ROOT`, membership cannot be verified and the pointer stops at the parent whether the member is present or omitted; a list position past the end of the document's array stops at the list. "Verified" means the mapper reads the member: through a setter or a creator parameter, or through a field when its declared spelling is present. An omitted member is named, by its primary wire name, only as the last segment of the path, inside an object the document holds, and only when its own binding member is a setter, creator parameter or record component (`{"items":[{},{}]}` → `/items/1/name`; on a SNAKE_CASE route `{"zipCode":""}` → `/zip_code` for a setter-bound `zipCode`), so hidden bound required members are named on omission; an omitted member that only a field writes (a public field, a field behind a renamed setter or creator parameter) and an omitted intermediate member or position stop at the parent. At most `MAX_SEGMENTS` (256) segments; per session, each owner class is introspected and asked of the projection once and each visited document object's keys are indexed once, and a property's matching keys in one object are computed once, stopping at the second match; list positions are read directly, never by walking the array; iterative; never throws (a failure yields the pointer verified so far). `static String toPointer(String jakartaPath, @Nullable Type rootType, ObjectMapper mapper)` parses the property-path string (a numeric bracket is a position, any other bracket an opaque marker, a negative or overflowing position or an unclosable bracket ends the parse, a container-element node contributes only its position) and resolves it in mapper-only mode without a document. `static String loggablePath(@Nullable String)` renders a path string for logs through the same parser, stopping at the first bracket of any kind, which renders `[]` (`byKey[ZZKEY].name` and `byKey[0].ZZKEY].name` → `byKey[]`; `items[0].name` → `items[]`: without the validated type a position cannot be told from a key shaped like one, so this fallback never renders positions); `loggablePath(@Nullable PropertyPath)` renders positions and continues past opaque segments (`byKey[].name`, `lists[0][1]`); both remove ISO control characters, U+2028/U+2029 and Unicode format characters (bidirectional overrides, zero-width characters) and cut to 512 characters |

The four `DecimalString` serdes are INTERNAL too, public only so sibling framework modules can reference
them; applications use `@DecimalString` and never name them.

| Type | Shape |
|---|---|
| `DecimalStringSerializer`, `DecimalStringDeserializer` | INTERNAL routers named by `@DecimalString`, `public final` with public no-arg constructors; `createContextual` returns the value serde for a `BigDecimal` property and otherwise Jackson's standard serde for the property's type, which applies the value serde to each element; an unsupported property type, or an any-getter or any-setter member, fails with a bounded message naming the property |
| `DecimalStringValueSerializer`, `DecimalStringValueDeserializer` | INTERNAL value serdes, `public final` with public no-arg constructors; they delegate the bounded plain form and the string-only grammar and bound to `BigDecimalAsStringSerializer` and `BigDecimalStrictStringDeserializer` |

An application reaches the registry through `dev.vertique.core.json.JsonProfileRegistry`,
which `vertique-core` owns and documents. What this module promises an application is the three
profile ids and their recipes, the two configuration keys, `JacksonDefaults` and the factories
beside it, the opt-in serdes, `@DecimalString` and its constants, the projection contract above, and
the `JsonProfileCodec` extension point.

---

## Dependencies

| Artifact | Scope | Purpose |
|----------|-------|---------|
| `dev.vertique:vertique-core` | compile | `JsonProfileId`, `JsonProfileCodec`, `JsonProfileRegistry`, `JsonCodecException`, `JsonProfileConfigurationException`, `@JsonProfile`, `@KeyedBy`, `ConfigurationException`, `ConfigParser`, `ComposeValidator`, `ApplicationStartupStep`, `LifecyclePhase`, `VertiqueJson`, `ProcessJsonCodec`, `InputFieldNameResolver` — the codec-neutral projection contract `JacksonFieldNameResolver` implements |
| `io.vertx:vertx-core` | compile | `DatabindCodec.mapper()`, the Vert.x Jackson module, `JsonObject`, `JsonArray` |
| `com.fasterxml.jackson.core:jackson-databind` | compile | `ObjectMapper`, `Module`, `BeanDeserializerModifier`, `ContextualDeserializer` |
| `com.fasterxml.jackson.datatype:jackson-datatype-jsr310` | compile | `JavaTimeModule` — ISO-8601 `java.time` support in the `vertique` defaults |
| `com.fasterxml.jackson.datatype:jackson-datatype-jdk8` | compile | `Jdk8Module` — `Optional*` support, and serialize-only `java.util.stream` support, in the `vertique` defaults |
| `com.google.dagger:dagger` | compile | `@Module`, `@Multibinds`, `@Binds`, `@Provides` |
| `jakarta.inject:jakarta.inject-api` | compile | `@Singleton`, `@Inject` |
| `org.projectlombok:lombok` | test | Builder fixtures in the pointer-resolver tests |
