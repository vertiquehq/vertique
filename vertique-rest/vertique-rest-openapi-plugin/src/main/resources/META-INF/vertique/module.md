<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# REST OpenAPI Plugin Module

> **Status:** Stable
> **Package:** `dev.vertique.openapi`
> **Artifact:** `vertique-rest-openapi-plugin`

A thin build-time module that provides Swagger `ModelConverter`s and two `OpenAPIExtension`s for the swagger-maven-plugin. `FutureModelConverter` unwraps `Future<T>` return types to `T`, `SseModelConverter` resolves SSE `ReadStream` return types to a string schema, `BigDecimalModelConverter` resolves a `BigDecimal` held by a `@DecimalString` schema property to the decimal string schema (every other `BigDecimal` stays a number), `ScalarOptionalModelConverter` resolves `OptionalInt`/`OptionalLong`/`OptionalDouble` to scalar schemas, `VertxJsonModelConverter` resolves Vert.x `JsonObject` and `JsonArray` to a plain object and array, and `RequestParamsExtension` expands `@RequestParams`-annotated parameter objects into individual OpenAPI parameters — so the generated spec reflects the actual JAX-RS contract rather than the framework's internal wrapper/aggregation types. `SecurityRequirementsExtension` makes the `security` of each generated operation the one the runtime enforces (see below). Each model converter also initializes swagger-core's shared registry under the `ModelConverters` monitor before the Maven plugin registers application-specific converters, keeping parallel Maven reactor builds deterministic.

---

## When To Use It

Add `vertique-rest-openapi-plugin` to the **swagger-maven-plugin classpath** (build-time only) when
generating OpenAPI from JAX-RS resources that return `Future`, SSE `ReadStream`, use
`BigDecimal` / scalar `Optional*` wire forms, or aggregate parameters with `@RequestParams`. List
the model converter class names explicitly in the plugin configuration — they are not
ServiceLoader-discovered; the `OpenAPIExtension` is. Do not put this artifact on an application runtime classpath; it has no
runtime role.

---

## Model Converters

`swagger-maven-plugin` constructs configured model converters before registering them with swagger-core. `ConverterRegistryBootstrap` synchronizes the lazy first initialization of swagger-core's process-wide registry at converter construction time. This preserves the application-specific opt-in converter lists while allowing unrelated Maven modules to build in parallel; do not replace this guard with a reactor-wide serial build.

Model converters are **not** auto-discovered — each application module's `pom.xml` must list the fully-qualified class name(s) under `swagger-maven-plugin`'s `<modelConverterClasses>` (see [Configuration](#configuration) below). Every converter must guard `chain.next()` with `chain.hasNext()`: a converter cannot know whether it is last in the configured chain, and an unconditional `chain.next()` throws `NoSuchElementException` when it is.

### FutureModelConverter

```java
public class FutureModelConverter implements ModelConverter {
    @Override
    public Schema<?> resolve(AnnotatedType type, ModelConverterContext context,
                          Iterator<ModelConverter> chain) {
        // If the type is Future<T>, unwrap to T and restart resolution via context.resolve
        // Otherwise, delegate to the next converter in the chain
        // Returns null (not a chain.next() call) when this is the last converter
    }
}
```

**What it does:**
- Intercepts Swagger model resolution during OpenAPI spec generation
- Detects `io.vertx.core.Future<T>` types
- Extracts the type parameter `T` and restarts resolution at the head of the converter chain (`context.resolve`) so every registered converter sees the payload type
- Result: `Future<GreetingResponse>` becomes `GreetingResponse` in the spec; `Future<ReadStream<SseEvent>>` reaches `SseModelConverter` regardless of registration order

**Why a separate module:**
The swagger-maven-plugin runs during the Maven `compile` phase and loads ModelConverters from its own classpath. Putting `FutureModelConverter` in the `rest` module would require the swagger-maven-plugin to depend on the entire `rest` module and all its transitive dependencies. This separate module has minimal dependencies (swagger-core-jakarta, swagger-jaxrs2-jakarta, jakarta.ws.rs-api, and vertx-core; see [Dependencies](#dependencies)) to avoid classpath pollution.

### SseModelConverter

```java
public class SseModelConverter implements ModelConverter {
    @Override
    public Schema<?> resolve(AnnotatedType type, ModelConverterContext context,
                          Iterator<ModelConverter> chain) {
        // If the type is ReadStream<SseEvent>, resolve to a string schema
        // (SSE responses are text/event-stream, not a structured JSON schema)
        // Otherwise, delegate to the next converter in the chain
        // Returns null (not a chain.next() call) when this is the last converter
    }
}
```

**What it does:**
- Detects `io.vertx.core.streams.ReadStream<SseEvent>` return types
- Resolves them to a `string` schema in the OpenAPI spec (SSE is a plain-text streaming format)
- Prevents Swagger from trying to generate a JSON schema for the `ReadStream` wrapper

**Configuration** — add alongside `FutureModelConverter` in the swagger-maven-plugin config.
Declaration order does not matter: `FutureModelConverter` unwraps `Future<T>` and restarts
resolution, and Swagger's plugin path also loses `<modelConverterClasses>` order (Jackson
deep-copy into a `HashSet` before `buildModelConverters`):

```xml
<modelConverterClasses>
    <modelConverterClass>dev.vertique.openapi.FutureModelConverter</modelConverterClass>
    <modelConverterClass>dev.vertique.openapi.SseModelConverter</modelConverterClass>
</modelConverterClasses>
```

Both converters must be listed when SSE endpoints are present in the application.

### BigDecimalModelConverter

```java
public final class BigDecimalModelConverter implements ModelConverter {
    @Override
    public Schema<?> resolve(AnnotatedType type, ModelConverterContext context,
                          Iterator<ModelConverter> chain) {
        // If the call is for java.math.BigDecimal, the property carries dev.vertique.json.DecimalString
        // (matched by name) and is a schema property, resolve to a string schema with
        // format "decimal", pattern "^-?[0-9]+(\.[0-9]+)?$", and maxLength 100
        // Otherwise, delegate to the next converter in the chain
        // Returns null (not a chain.next() call) when this is the last converter
    }
}
```

**What it does:**
- Detects the resolve call whose raw class is exactly `java.math.BigDecimal` for a schema property annotated with `dev.vertique.json.DecimalString` (matched by fully qualified name, so this module has no `vertique-json` dependency)
- Resolves it to a `string` schema (`format: decimal`) instead of Swagger's default `number` schema; an unannotated `BigDecimal`, a body parameter, a return value and a `Future<BigDecimal>` payload stay numbers
- Publishes strings for one container level: `BigDecimal`, `Optional<BigDecimal>`, `BigDecimal[]`, and a `Collection` of any kind (`List`, `Set`, `Deque`, `Queue` and so on) or `Map` (values) whose own last type argument is `BigDecimal`. Nested containers and a list subclass with a fixed element type are left to the next converter, which publishes the stock schema. Swagger hands the converter a type with wildcards resolved and `Optional` unwrapped, so an annotated `List<? extends BigDecimal>` and `Optional<List<BigDecimal>>` look like a `List<BigDecimal>` and are published as strings here, while the runtime refuses them
- Sets `pattern: ^-?[0-9]+(\.[0-9]+)?$` and `maxLength: 100` so the generated spec's validation bounds describe the same plain-decimal grammar `dev.vertique.json.BigDecimalStrictStringDeserializer` (`vertique-json` module) enforces at runtime — the anchors (`^`/`$`) are explicit on the spec side because JSON Schema `pattern` matching has ECMA-262 *search* (unanchored) semantics, unlike the deserializer's `Matcher.matches()` call, which is implicitly anchored

**`vertique-strict` pairing contract:**
- The string form is **per property**: only a `@DecimalString` property is published as a string, so one spec mixes number and string decimals. It does **not** apply to `Map<BigDecimal, ?>` **keys** — see the map-key caveat below
- Register it when any DTO property carries `@DecimalString`, so the spec's schema type (a decimal string) matches the runtime wire form of that property
- The `pattern` and `maxLength` values describe the same decimal grammar as `BigDecimalStrictStringDeserializer` (plain decimal literal, no exponent notation, ≤100 characters), but the spec-side pattern is anchored (`^...$`) while the deserializer's pattern is not — `Matcher.matches()` needs no anchors, an unanchored JSON Schema `pattern` would accept any string merely containing a digit run. Keep the *grammar* in lockstep if either changes; the anchor difference is deliberate and permanent. This is not a perfect substitute for the runtime check, and the residual is **engine-dependent**: a *Java*-based validator may still accept a value carrying one trailing line terminator that the deserializer rejects with a 400, because Java's `$` matches before a final terminator by default — and Java's terminator set is wider than `\n` alone, covering `\n`, `\r\n`, `\r`, `U+0085` (NEL), `U+2028` (LS) and `U+2029` (PS). An *ECMA-262* validator has no such gap: without the `m` flag its `$` matches only at the end of input, so a generated JavaScript client is **stricter** here than a JVM one. Only a single final terminator slips through *on the Java side* (`"1.50\n\n"` and `"1.50\nX"` are rejected everywhere), and the direction is always safe — the runtime still rejects at the boundary, so the residual costs a client-side rejection that never happens, never a server-side acceptance that should not
- **Map keys are not bounded in the published spec.** Swagger resolves a `Map<BigDecimal, ?>` to `additionalProperties` describing only the **value** type; this converter is never asked to resolve the key type. OAS 3.0.1 has no `propertyNames` keyword, so the generated spec bounds neither the grammar nor the length of the map's property names. `BigDecimalKeyDeserializer` (`vertique-json`) still rejects an exponent-form or over-100-character key at runtime with a 400 — the runtime is the stricter side — but a client generated from the spec will not pre-validate keys, and the spec does not advertise the constraint. When a published contract must bound decimal keys, model the map as an array of key/value objects instead (e.g. `[{"key": "1.50", "value": ...}]`), each with its own `@Schema`-annotated `key` property, rather than relying on `additionalProperties`

**Configuration** — add alongside `FutureModelConverter` when the application uses the `vertique-strict` JSON profile:

```xml
<modelConverterClasses>
    <modelConverterClass>dev.vertique.openapi.FutureModelConverter</modelConverterClass>
    <modelConverterClass>dev.vertique.openapi.BigDecimalModelConverter</modelConverterClass>
</modelConverterClasses>
```

### VertxJsonModelConverter

```java
public final class VertxJsonModelConverter implements ModelConverter {
    @Override
    public Schema<?> resolve(AnnotatedType type, ModelConverterContext context,
                          Iterator<ModelConverter> chain) {
        // JsonObject -> object schema with no properties
        // JsonArray -> array schema whose items accept any value
        // Otherwise, delegate to the next converter in the chain
        // Returns null (not a chain.next() call) when this is the last converter
    }
}
```

**What it does:**
- Resolves `io.vertx.core.json.JsonObject` to an `object` schema with no properties and `io.vertx.core.json.JsonArray` to an `array` schema whose items accept any value, instead of swagger-core's bean description (`map` and `empty`, or `list`, `null` and `empty`, properties)
- Matches the shapes the runtime schema generators publish for the two wrappers

**Configuration** — opt-in like the other converters: it is not auto-discovered, so list it under `<modelConverterClasses>` when the application's contract uses either wrapper:

```xml
<modelConverterClasses>
    <modelConverterClass>dev.vertique.openapi.VertxJsonModelConverter</modelConverterClass>
</modelConverterClasses>
```

### ScalarOptionalModelConverter

```java
public final class ScalarOptionalModelConverter implements ModelConverter {
    @Override
    public Schema<?> resolve(AnnotatedType type, ModelConverterContext context,
                          Iterator<ModelConverter> chain) {
        // OptionalInt    -> integer / int32
        // OptionalLong   -> integer / int64
        // OptionalDouble -> number  / double
        // Otherwise, delegate to the next converter in the chain
        // Returns null (not a chain.next() call) when this is the last converter
    }
}
```

**What it does:**
- Detects the JDK's three non-generic scalar optionals — `java.util.OptionalInt`, `java.util.OptionalLong`, `java.util.OptionalDouble`
- Resolves them to the scalar schema matching their real wire form instead of Swagger's default JavaBean schema (`{empty, present, asInt}`)
- Leaves generic `Optional<T>` untouched — swagger-core already unwraps it natively (see [Optional properties in generated specs](#optional-properties-in-generated-specs))

**Why it is needed:** swagger-core's Jackson-backed model resolver unwraps `java.util.Optional<T>` because Jackson registers it as a `ReferenceType`. The scalar optionals are not generic types and carry no such registration, so the resolver falls back to bean introspection and emits their accessor surface. At runtime, Jackson's `Jdk8Module` (registered by `dev.vertique.json.JacksonDefaults` in `vertique-json`) writes a present scalar optional as a plain JSON number and omits an empty one — so the bean schema is a pure spec/wire mismatch.

**Pairing contract:**
- Unlike `BigDecimalModelConverter`, this converter encodes **no profile-specific policy** — the scalar wire form it describes is what `Jdk8Module` produces under every profile built on `JacksonDefaults`, both `vertique` and `vertique-strict`
- Register it whenever any DTO in the scanned `resourcePackages` exposes an `OptionalInt`, `OptionalLong`, or `OptionalDouble` property

**Configuration** — add alongside `FutureModelConverter`:

```xml
<modelConverterClasses>
    <modelConverterClass>dev.vertique.openapi.FutureModelConverter</modelConverterClass>
    <modelConverterClass>dev.vertique.openapi.ScalarOptionalModelConverter</modelConverterClass>
</modelConverterClasses>
```

### Optional properties in generated specs

How an optional property surfaces in the generated spec depends on which optional type it uses:

| Java property type | Generated schema | Converter needed |
|---|---|---|
| `Optional<String>` | `string` | none — unwrapped natively |
| `Optional<List<String>>` | `array` of `string` | none — unwrapped natively |
| `Optional<BigDecimal>` | `number`, or the decimal string schema when the property carries `@DecimalString` | `BigDecimalModelConverter` only for an annotated property |
| `OptionalInt` | `integer` / `int32` | `ScalarOptionalModelConverter` |
| `OptionalLong` | `integer` / `int64` | `ScalarOptionalModelConverter` |
| `OptionalDouble` | `number` / `double` | `ScalarOptionalModelConverter` |

In every case the property is **neither `required` nor `nullable`**. That matches the runtime wire form: `JacksonDefaults` sets `NON_ABSENT` inclusion, so an empty optional is **omitted** from the payload rather than written as JSON `null`.

**Clients omit, they do not send `null`.** The generated schema is not nullable, so any consumer that validates against this spec — a generated client, an API gateway, a contract test's request-validation filter, or the opt-in `openapi-contract` strategy — rejects an explicit `"prop": null`. The default `web-validation` strategy does *not* read `openapi.json` — `vertique-rest-validation` synthesizes its schemas from the Java types at runtime — so on that path an explicit `null` is accepted and bound to `Optional.empty()`. Omitting the property is therefore the portable form — accepted on every path, and binding identically.

---

## OpenAPI Extensions

Unlike model converters, `OpenAPIExtension`s are discovered automatically by swagger-core's `ServiceLoader` mechanism via `META-INF/services/io.swagger.v3.jaxrs2.ext.OpenAPIExtension`. Simply having this artifact on the swagger-maven-plugin classpath is enough — no `pom.xml` configuration entry is required, unlike `modelConverterClasses` above.

### RequestParamsExtension

```java
public class RequestParamsExtension extends AbstractOpenAPIExtension {
    @Override
    public ResolvedParameter extractParameters(List<Annotation> annotations, Type type,
            Set<Type> typesToSkip, Components components, Consumes classConsumes,
            Consumes methodConsumes, boolean includeRequestBody, JsonView jsonViewAnnotation,
            Iterator<OpenAPIExtension> chain) {
        // If the parameter type carries the framework's @RequestParams annotation, expand its
        // record components (or fields, for a regular POJO) into individual query/path/header/
        // cookie OpenAPI parameters. Otherwise, delegate to the next extension in the chain.
    }
}
```

**What it does:**
- Mirrors Swagger's built-in `@BeanParam` expansion for the framework's own `@RequestParams` class-level marker
- Expands each `@QueryParam`/`@PathParam`/`@HeaderParam`/`@CookieParam`-annotated record component (or field, for non-record POJOs) into its own OpenAPI `Parameter`
- Honors `@DefaultValue` (sets the schema default) and `jakarta.annotation.@Nullable` (marks the schema `nullable`); both make a query, header or cookie parameter optional, but a path parameter is always `required: true`, as OpenAPI demands
- Registers complex member types in `components/schemas` and references them by `$ref` to the resolved schema name (a type declared with `@Schema(name = ...)` is referenced by that name), rather than inlining

**Limitation:** `@FormParam` fields are not included in the generated spec because form parameters belong to a request body, not individual OpenAPI parameters. The runtime correctly binds `@FormParam` record components; only spec generation omits them.

**Registration** — declared via `ServiceLoader`, so no `pom.xml` change is required in consumer modules beyond including `rest-openapi-plugin` on the swagger-maven-plugin classpath (see [Configuration](#configuration)); the service file is packaged at `META-INF/services/io.swagger.v3.jaxrs2.ext.OpenAPIExtension`.

### SecurityRequirementsExtension

Swagger's reader adds the class-level `@SecurityRequirement` requirements to every operation and then appends the method's own, so an unmodified build-time `openapi.json` lists both. The runtime resolves one level only, and this extension makes the generated operation match it:

1. the method declares requirements (`@SecurityRequirement`, `@SecurityRequirements` or `@Operation(security = ...)`): the operation lists those, **replacing** the class-level ones;
2. otherwise the resource class declares requirements: the operation lists those;
3. otherwise an empty `@SecurityRequirements({})` on the method or on the class that declares it: the operation gets `security: []` (public);
4. otherwise the operation has no `security` member, and the document level applies.

An empty `@SecurityRequirements({})` on a method does not clear a class-level requirement, as at runtime. `@OpenAPIDefinition(security = ...)` is not touched. A `combine` requirement keeps its AND-group shape.

**Limitation:** the requirements are read from the method and the declarations it overrides, as the runtime reads them. The empty marker is read only from the method and the class that declares it, so a marker on a subclass of that class is not seen at build time. A marker inherited from a superclass or interface is not honoured by the runtime (it refuses to start), and the build-time file does not treat it as a marker either unless the superclass declares the method.

**Registration** — `ServiceLoader`, like `RequestParamsExtension`: no `pom.xml` change beyond having this artifact on the swagger-maven-plugin classpath.

---

## Configuration

The plugin is configured in the application module's `pom.xml`:

```xml
<plugin>
    <groupId>io.swagger.core.v3</groupId>
    <artifactId>swagger-maven-plugin-jakarta</artifactId>
    <configuration>
        <outputFileName>openapi</outputFileName>
        <outputPath>${project.build.directory}/classes</outputPath>
        <outputFormat>JSONANDYAML</outputFormat>
        <resourcePackages>
            <package>dev.vertique.examples.hello.resource</package>
        </resourcePackages>
        <prettyPrint>true</prettyPrint>
        <modelConverterClasses>
            dev.vertique.openapi.FutureModelConverter
        </modelConverterClasses>
    </configuration>
    <dependencies>
        <dependency>
            <groupId>dev.vertique</groupId>
            <artifactId>vertique-rest-openapi-plugin</artifactId>
            <version>${project.version}</version>
        </dependency>
    </dependencies>
    <executions>
        <execution>
            <phase>compile</phase>
            <goals>
                <goal>resolve</goal>
            </goals>
        </execution>
    </executions>
</plugin>
```

**Key configuration points:**
- `resourcePackages`: The Java package(s) to scan for JAX-RS annotated classes
- `modelConverterClasses`: Must include `dev.vertique.openapi.FutureModelConverter` (and `SseModelConverter` when SSE endpoints are present; `BigDecimalModelConverter` when any DTO property carries `@DecimalString`, and `ScalarOptionalModelConverter` when any DTO exposes an `OptionalInt`/`OptionalLong`/`OptionalDouble` property). Declaration order is not load-bearing — `FutureModelConverter` restarts resolution after unwrap, and the plugin's configuration deep-copy does not preserve list order. With more than one entry, prefer the nested `<modelConverterClass>` element form
- `outputPath`: Set to `${project.build.directory}/classes` so the generated spec is on the runtime classpath
- `outputFormat`: `JSONANDYAML` generates both `openapi.json` and `openapi.yaml`
- `RequestParamsExtension` needs no entry here — it is picked up automatically via `ServiceLoader` once the `<dependency>` above is present

---

## Dependencies

This module has deliberately minimal dependencies:
- `swagger-core-jakarta` (for `ModelConverter`, `AnnotatedType`, `ModelConverterContext`)
- `swagger-jaxrs2-jakarta` (for `OpenAPIExtension`, `AbstractOpenAPIExtension`, `ResolvedParameter`)
- `jakarta.ws.rs-api` (for the `@QueryParam`/`@PathParam`/`@HeaderParam`/`@CookieParam`/`@DefaultValue`/`@Consumes` annotations inspected by `RequestParamsExtension`)
- `vertx-core` (for the `Future` class reference in `FutureModelConverter`)
- `jackson-databind` (for `JavaType`, read by the model converters)

It is not a runtime dependency of applications. It is only used as a `<dependency>` of the swagger-maven-plugin during the build.

---

## Runtime Impact

This module itself runs only at build time — see [Dependencies](#dependencies) above. Whether a defect in its output also affects a deployed application's runtime behavior depends on which request-validation strategy that application selects:

- **Default `web-validation` strategy** (`vertique-rest-validation`) never loads `openapi.json`; it synthesizes request-body schemas from the Java types at runtime, and routing is always built directly from JAX-RS metadata, never from the spec. On this path, a defect in this module's converters or extension affects only the published documentation and any client generated from the spec.
- **Opt-in `openapi-contract` strategy** (`vertique-rest-openapi-validation`) loads `openapi.json` at runtime and validates requests against it. An application on that strategy also has its request validation shaped by this module's output.

---

## Troubleshooting

**Generated spec shows `Future` instead of the response type:**
- Verify `modelConverterClasses` includes the fully qualified class name
- Verify the `rest-openapi-plugin` dependency is listed under the swagger-maven-plugin `<dependencies>` section (not the project dependencies)

**operationId mismatch:**
- Check the generated `target/classes/openapi.json` to see what operationIds were generated
- The operationId comes from `@Operation(operationId = "...")` or defaults to the method name
- At runtime, `JaxRsRouteRegistrar` derives routing directly from JAX-RS annotations; the generated `openapi.json` is documentation-only on the default `web-validation` path and is loaded only by the opt-in `openapi-contract` strategy
