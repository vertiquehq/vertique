<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Codegen MCP Tool Processor

> **Status:** Stable
> **Package:** `dev.vertique.codegen.mcp`
> **Artifact:** `vertique-codegen-mcp`
> **Depends on:** `vertique-codegen-core`, `vertique-mcp-core`, `vertique-core`, `vertique-security-core`, `vertique-sanitization`, `com.palantir.javapoet:javapoet`

`vertique-codegen-mcp` is the annotation processor that turns every `@McpTool`-annotated method into
generated Model Context Protocol dispatch source: one package-private invoker per tool and one
explicit `GeneratedMcpToolsModule` Dagger module that multibinds them. Tool dispatch therefore needs
no classpath scanning and no reflective invocation — the generated invoker calls the application
method directly.

The processor is also the module's validation gate. A tool declaration the generated code could not
call directly, name unambiguously, or represent honestly in JSON is a **compile error**, not a
degraded runtime binding. There is no reflective fallback to fall back to.

---

## When To Use It

An application that publishes MCP tools with `@McpTool` needs this processor active. It pairs with
`vertique-mcp-core` (the annotations and descriptor/invoker contracts it reads and the generated
source implements) and `vertique-mcp-server` (which injects the generated multibindings and composes
the runtime).

This processor is part of the `vertique-codegen-all` facade, so an application does not select it.
An application on `vertique-app-parent` already has it. An application with its own parent imports
`vertique-bom` and uses the versionless `dagger-compiler` and `vertique-codegen-all` entries; see
`docs/packaging.md`. The facade is the supported setup.
Without it no MCP source is generated and the application composes with an empty tool set.

The processor emits no runtime Dagger module of its own and contributes nothing to the application
classpath beyond its generated source.

---

## Core Concepts

### One invoker per tool, one module for the registry

For every accepted tool the processor writes a package-private
`<DeclaringType>_<method>_McpToolInvoker`. The invoker is Dagger-constructed with the application's
tool bean, builds its immutable `McpToolDescriptor` once during composition, and calls the tool
method directly.

All invokers are then bound by one generated module:

```java
@Generated("dev.vertique.codegen.mcp.McpToolProcessor")
@Module
public abstract class GeneratedMcpToolsModule {

    @Provides
    @IntoSet
    static McpToolInvoker weatherTools_lookup_invoker(WeatherTools_lookup_McpToolInvoker invoker) {
        return invoker;
    }

    @Provides
    @IntoSet
    static McpToolDescriptor weatherTools_lookup_descriptor(WeatherTools_lookup_McpToolInvoker invoker) {
        return invoker.descriptor();
    }
}
```

Install `GeneratedMcpToolsModule` in the application's Dagger component. **This module is the whole
tool registry** — a tool that is not bound here does not exist at runtime. The descriptor binding is
derived from the invoker instance rather than rebuilt, so the published descriptor set and the
dispatchable invoker set cannot drift apart.

### Generated invoker constructor threads an optional Bean Validation `Validator`

Every generated invoker's `@Inject` constructor additionally accepts
`java.util.Optional<jakarta.validation.Validator>`, resolved from the application's Dagger graph
through `vertique-mcp-server`'s `McpServerModule.@BindsOptionalOf Validator` — no source change is
required in `GeneratedMcpToolsModule` itself, since Dagger resolves the parameter directly when
constructing the invoker, the same way it already resolves `InputObjectProcessor`. `prepare()`'s
stage 4 Bean Validation call routes through it: `McpBeanValidation.validate(input, validator)`, which
falls back to `vertique-mcp-core`'s zero-config static default when the optional binding is absent —
so a composition that binds no `Validator` at all sees byte-for-byte unchanged behavior.

### Generated `prepare()` maps conversion failures to invalid arguments

`prepare()`'s stage 3 materializes the generated `Input` carrier through the tool runtime, which
converts the arguments with the tool's effective JSON profile. A conversion the profile refuses (its
neutral `dev.vertique.core.json.JsonCodecException`), an `IllegalArgumentException` or a
`ClassCastException` all become the same `McpInputRejectionException` with the fixed text
`Invalid tool arguments: materialization failed`, carrying the failure as its cause and no detail of
the value. The generated source names no Jackson data-binding or streaming type; the only Jackson
name it carries is the `@JsonProperty` annotation on the carrier's components.

### Where the generated module lands

The module is emitted into the longest common package prefix of every tool's declaring type.
Because the generated invokers are package-private and always land in their declaring type's own
package, **every tool's declaring type must live in one single package** — the module's package.
Tools spread across sibling packages cannot compile, and no output-package override changes that:

```xml
<compilerArgs>
    <arg>-Avertique.codegen.package=com.example.app.mcp</arg>
</compilerArgs>
```

The override only pins which single package the module (and therefore every tool) must use. A tool
outside the resolved package is a compile error that names this option, rather than a generated
module that does not compile.

### Deterministic, all-or-nothing emission

The processor runs once, in the first round that contains any `@McpTool`. A validation failure does not retry, and a tool that only appears in a later round (for example one generated by another processor) is not processed.

A failure to write a generated invoker or the module is reported as a compile error (`Failed to write ...` with the underlying reason). Generated names are not checked against existing classes: an invoker is named for the declaring type's simple name and the method, so two nested types with the same simple name that each declare a tool method of the same Java name (with different tool names) in one package clash inside one compilation and fail that way, and the same `GeneratedMcpToolsModule` from a dependency or another module is not detected. Two units can only get different module packages by placing their tool types in different packages, because every tool must live in the module's package.

Tools are grouped by declaring type and ordered by declaring type and method name, and the generated
module's bindings are ordered by tool name, so repeated builds of the same inputs produce
byte-identical source. When any validation diagnostic is reported the
processor emits nothing; a package-resolution failure discovered during module emission can leave
already-written invoker sources behind, but the compilation still fails, so a partial registry can
never bind.

### Effective JSON profile is resolved at compile time

The processor resolves the tool's `@JsonProfile` method-over-type, validates and normalizes the id
through `JsonProfileId`, and emits the normalized id as a nullable **typed `JsonProfileId` literal**
(`JsonProfileId.of("…")`) on the invoker — not a raw string. A blank annotation value is a compile
error. Resolving the remaining tail of the precedence chain — the MCP boundary default, then the global
default, floored at the shared managed-edge effective profile (`json.jsonProfile`, or the reserved
`vertique` id when unset) — and rejecting an unknown id belongs to composition in
`vertique-mcp-server`.

### Generated parameter carriers and metadata

For every parameterized tool the processor emits:

- a private nested `Input` record whose components are named **positionally** —
  `argument0`, `argument1`, ... — so a carrier component can never collide with another regardless of
  the declared protocol names;
- `@JsonProperty(protocolName)` on each component, so the wire's declared argument name (which may be
  a Java keyword, contain hyphens, or otherwise not be a legal identifier) is preserved exactly
  without deriving a Java identifier from it;
- each parameter's resolved final effective input-policy chain as normalized base
  `@Canonicalize`/`@Sanitize` annotations on the component (never `@Skip*`), resolved at compile time
  by the package-private `McpInputPolicyResolver` through the shared `ElementInvocationPolicies`
  adapter — route-level chains for the tool method over its declaring type, then each parameter's own
  override;
- every other annotation declared on the source parameter, copied verbatim (members included) in
  declaration order, and the type-use annotations of the parameter type on the component type, so
  argument binding, the input schema and stage 4 see what the tool method declares (see the copy rule
  below);
- a position-stable `List<McpToolParameterMetadata>` pairing each component name with its external
  protocol name and description.

`McpInputPolicyResolver` derives policies through the same `vertique-sanitization` adapter the
JAX-RS codegen resolver uses, so the two transports cannot drift apart. The derivation is hierarchy-
and composed-annotation-aware: a policy declared only on a superclass, an implemented interface, or
reached through a meta-annotated composed annotation is honored exactly as the reflective runtime
honors it. An inherited conflict — the merged view of an element (its own declaration, its
superclasses, and its interfaces) declaring both an additive policy and its `@Skip*` counterpart — is
a compile error whose message names both declaration sites; a route-level conflict is reported at the
method, and a parameter-level conflict is reported at the parameter.

### A handler's return type is adapted onto `McpToolResult`, never coerced to a partial shape

Exactly four handler return shapes are accepted: a plain `T`, a `Future<T>`, a handler-authored
`McpToolResult<T>`, and a `Future<McpToolResult<T>>`. Every other declared return type — `void`,
`Future<Void>`, a raw or wildcard result, an SDK or Reactor type, `RoutingContext` — is a compile
error, so the generated invoker always has an honest adaptation to emit.

The generated `invoke()` always returns `Future<McpToolResult<?>>`:

| Declared shape | Generated adaptation |
|---|---|
| `T` | `Future.succeededFuture(McpToolResult.text(value))` for a `String`, or `McpToolResult.structured(value)` for any other type |
| `Future<T>` | The same `text`/`structured` choice, applied via `.map(...)` on the resolved value; a failed `Future<T>` propagates its failure unchanged — no `McpToolResult` is ever built |
| `McpToolResult<T>` | Wrapped in an already-succeeded `Future`, passed through exactly as the handler built it, including `isError=true` |
| `Future<McpToolResult<T>>` | Passed through exactly as returned; a failed future again propagates its failure unchanged |

`McpToolResult` carries no partial or intermediate result state, and the emitter never fabricates
one: a settled invocation produces a complete `McpToolResult` or the future fails — there is no
third outcome for the caller to adapt.

### Access mode is derived from the annotations REST already uses

`@PermitAll`, `@DenyAll`, `@RolesAllowed`, and `@RequiresAction` resolve over the same ordered source
tiers REST uses: the concrete method, overridden superclass methods nearest-first, the unique
interface methods it overrides, the concrete type, superclass types nearest-first, then the type's
interfaces. The first tier that declares a policy wins, so a method-level source always overrides a
type-level one, and several interface candidates in one tier must agree.

| Resolved annotations | Published `McpAccessMode` |
|---|---|
| none | `PERMIT_ALL` (no roles, no action) |
| `@PermitAll` | `PERMIT_ALL` |
| `@DenyAll` | `DENY_ALL` |
| `@RolesAllowed` and/or `@RequiresAction` | `RESTRICTED`, composed with AND when both are present |

`@RequiresAction` conflicts with `@PermitAll` and `@DenyAll`, exactly as in REST. Each of these is a compile error as well: more than one of `@PermitAll`, `@DenyAll` and `@RolesAllowed` on the same element; a `@RolesAllowed` that names no role; a blank `@RequiresAction`, or one that is not exactly three dot-separated segments each matching `^[a-z][a-z0-9]*$` (for example `weather.city.read`); and disagreeing base or action declarations from unrelated interfaces in the same source tier. Inline
`@Authorized` declarations are unsupported on MCP tools and are rejected, including when inherited.

### A typed policy replaces inline security and publishes a fail-closed descriptor

A tool can instead reference a typed access policy with `@RequiresPolicy(Policy.class)` on the tool
method or its declaring type. The processor selects the policy before it applies any rule above. It
collects declarations from the tool's declaring type — the method, the interface and superclass
methods that correspond to it after generic substitution, and the whole type hierarchy — and a method
policy replaces the entire type policy. A policy's own `@Authorized`, scopes, roles and action are
part of that policy and are accepted; an inline `@Authorized` on the tool stays rejected.

For a typed tool the model carries `DENY_ALL` with no roles and no action, and the generated invoker
overrides `McpToolInvoker#accessPolicy()` to return `Optional.of(Policy.class)` while publishing that
`DENY_ALL` descriptor. A runtime that ignores the hook therefore refuses the tool. An inline-only
tool emits no hook and its descriptor is unchanged.

Each of these is one compile error naming the tool and the policy:

- Distinct policy references in the method set, or in the type set, including parent/child and
  diamond conflicts. The same policy repeated is accepted.
- A policy beside any inline `@RolesAllowed`, `@RequiresAction`, `@PermitAll`, `@DenyAll` or
  `@Authorized` on the method or type path.
- A policy that is not a public non-generic interface extending only `AccessPolicy`, declares members,
  has no requirement, has a blank role or scope or a malformed action, references another policy, or
  carries a security-scheme annotation or an observable composed security annotation.
- A policy the generated invoker cannot name: it, or a type enclosing it, is private, or is not public
  and outside the tool's package.

When the processor collects a tool's policy declarations, overloads, static or private methods and
package-private methods of another package that merely look like the tool method are not part of its
declaration set and are ignored; they never contribute a policy and are not rejected by that
collection. (A tool method name that is declared more than once in its declaring type, whatever the
modifiers of the other declarations, is still a compile error of its own, see Validation Boundaries.) A conflict in the type set is reported even when a method policy
would replace the type policy.

---

### Parameter annotations on the generated carrier

Jackson and the schema generator see only the generated `Input` record, never the tool method, so the
processor copies every annotation declared on a tool parameter onto its carrier component: Jackson
annotations (`@JsonFormat`, `@JsonAlias`, `@JsonDeserialize`, ...), custom `@JacksonAnnotationsInside`
composites, Jakarta Bean Validation constraints and `@Valid`, `@DecimalString`, and application
annotations. The exceptions:

- `@McpToolParam` is tool metadata, already turned into the protocol name and description;
- `@JsonProperty` belongs to the generator, which writes it from the protocol name. A parameter
  `@JsonProperty` whose value is empty or repeats the protocol name is dropped, with any other members
  it sets (`required`, `access`, ...); one naming a different wire name is a compile error naming the
  parameter, because the wire name comes from `@McpToolParam(name = ...)`. Keep `@JsonProperty` out of
  Jackson composites used on tool parameters: the check reads only a direct one;
- `@Canonicalize`, `@Sanitize`, `@SkipCanonicalization`, `@SkipSanitization`, and any annotation
  composed from them, are resolved across method, type and parameter into the one chain the component
  carries. A composed annotation that is also a Bean Validation constraint is still copied, so its
  constraints are enforced;
- type-use annotations the emitted component type already carries; see below.

The component type keeps the type-use annotations of the parameter type in the same positions: on
type arguments (`List<@NotBlank String>`, `Map<String, @Size(max = 40) String>`, `Optional<@Email String>`),
on array types and their elements, on nested generics, concrete collections and the outer type of an
inner class, and a type-use-only annotation on the type itself. An annotation that targets both
parameters and type uses (such as `@NotBlank` on `@NotBlank String`) is copied once, as a declaration
annotation, so validators and Jackson read it where they always have. Both input checks see the
carried constraints:

- the published input schema constrains each item where the generator can express it, so
  `List<@NotBlank String>` publishes `"items": {"type": "string", "minLength": 1}` and an empty item fails
  schema validation;
- Bean Validation enforces the rest per item, so a whitespace-only item of `List<@NotBlank String>`, or a
  future date in `List<@Past LocalDate>`, fails with `constraint validation failed`.

The generated invoker is a separate class in the tool's package, so a type an annotation member names
(`@JsonDeserialize(using = ...)`, a constraint payload) must be accessible from that package; a
`private` nested type fails compilation of the generated source.

### `@DecimalString` on tool parameters

Annotate a tool parameter with `@DecimalString` (from `vertique-json`) to have the argument read as a
JSON string rather than a JSON number; like any parameter annotation it is copied onto the matching
carrier component. The processor matches the annotation by name; it adds no dependency on
`vertique-json`, so the application must have that module on its compile classpath to use the
annotation.

The supported parameter shapes are `BigDecimal`, and one level of `Optional<BigDecimal>`,
`BigDecimal[]`, a `List`, `Set` or `Collection` of `BigDecimal`, or a `Map` of any key type with
`BigDecimal` values. For a collection or map type the content type is read from its resolved
`Collection<E>` or `Map<K, V>` supertype. Any other shape is a compile error naming the parameter: a
nested container such as `List<List<BigDecimal>>` or `Optional<List<BigDecimal>>`, a type with no type
arguments of its own such as a subclass of `ArrayList<BigDecimal>`, and any type holding a content
other than `BigDecimal`. A concrete collection or map such as `ArrayList<BigDecimal>`,
`TreeMap<String, BigDecimal>` or `EnumMap<K, BigDecimal>` is supported like its interface form. A
parameter the representability checks already reject (a raw, wildcard or type-variable type) keeps its
own error.

`@DecimalString` on a `@McpTool` method is a compile error naming the method, whatever its result
type, and on the cancellation-signal parameter is a compile error naming it; to render decimals in a result as strings, annotate the record fields of the result instead.

## Validation Boundaries

Validation is fail-fast per declaration: the first boundary a tool violates produces exactly one
targeted diagnostic and no model, so a rejected tool never produces a second, derived complaint.

| Boundary | What is required |
|---|---|
| Direct invocability | The tool method is `public`, concrete, non-generic (no type parameters), and an instance method on a Dagger-managed type with exactly one `@Inject` constructor; the declaring type is a `public`, concrete class (not an interface, enum, record or abstract class) that is top-level or a static nested class, never an inner class |
| Unique tool method name | A tool method's name is unique within its declaring type, because it names the generated invoker. An overload is rejected even when the sibling declaration carries no `@McpTool` |
| Protocol metadata | Every parameter other than the cancellation signal carries `@McpToolParam`, and the protocol names within one tool are unique; tool names are unique across the compilation and match `[A-Za-z0-9_.-]{1,128}`; the tool description and each parameter description are non-blank and at most 4,096 characters; a blank title is omitted; each `requiredClientCapabilities` entry matches `[A-Za-z][A-Za-z0-9_-]{0,127}` and is not repeated |
| Honest type contracts | No raw, wildcard, type-variable, or unresolved type in a parameter or result; no `void` result; no input member or result without a JSON schema representation (see [Collection and map types](#collection-and-map-types)); an `Optional` parameter is never `@NotNull` (Jakarta Validation), because requiredness is type-derived |
| Effective JSON profile | Resolved method-over-type; a blank id is rejected at compile time rather than surfacing as an unresolvable mapper during composition |
| `@DecimalString` placement | On a tool parameter it requires a supported shape (`BigDecimal`, or one `Optional`, array, `List`, `Set`, `Collection` or `Map` of `BigDecimal`); on a tool method it is always an error |
| Parameter `@JsonProperty` | A `@JsonProperty` on a tool parameter naming a wire name other than its protocol name is a compile error naming the parameter |
| Input-policy conflicts | A `@Canonicalize`/`@Sanitize` declaration and its `@Skip*` counterpart on the same element (method, declaring type, or parameter) is a compile error |

Output-schema synthesis stays a composition-time concern: a result type that is structurally valid
here but that the shared runtime schema generator cannot synthesize fails startup, before the router
is mounted.

### Collection and map types

A parameter or result may be any of these collection and map types. In the input schema a collection
is a JSON array of its element schema and a map is a JSON object whose `additionalProperties` is the
value schema; in the output schema each publishes the same schema as its interface form:

- the interfaces `Iterable`, `Collection`, `List`, `Set`, `SortedSet`, `NavigableSet`, `Queue`,
  `Deque`, `Map`, `SortedMap` and `NavigableMap`, which the tool's JSON profile binds to a default
  implementation;
- a concrete collection or map class with type arguments of its own, such as `ArrayList<T>`,
  `LinkedHashSet<T>`, `ArrayDeque<T>`, `TreeMap<K, V>`, `ConcurrentHashMap<K, V>` or
  `EnumMap<K, V>`, which the profile binds to the declared class.

The element, key and value types must themselves be representable, so `ArrayList<InputStream>` is
still rejected. Other platform collection and map types stay a compile error naming the type: any
other abstract type or interface, such as `BlockingQueue<T>`, `EnumSet<E>` or `AbstractList<T>`, and a
type with no type arguments of its own, such as `Properties`. An `EnumMap` argument whose key is not a
constant of the enum fails materialization and is rejected as invalid tool arguments. A sorted or
priority container (`TreeSet`, `TreeMap`, `PriorityQueue`, and the `SortedSet`/`SortedMap` interfaces)
needs `Comparable` elements or keys; with any other element type every non-empty argument fails
materialization the same way.

---

## Common Mistakes

### Expecting a reflective fallback

There is none. If the generated invoker cannot call the method directly — a non-public method, an
abstract or static method, a declaring type Dagger cannot construct — the build fails. That is the
design: an MCP tool either dispatches directly or does not ship.

### Tools spread across unrelated packages

Generated invokers are package-private and always land in their declaring type's package, so every
tool's declaring type must live in the one generated-module package. Keep tool types in a single
package; `-Avertique.codegen.package` only pins which package that is.

### Forgetting to install `GeneratedMcpToolsModule`

The processor writes the module but cannot install it. Without the module in the application's Dagger
component, the server composes with an empty tool set and no error is reported by the compiler —
`vertique-mcp-server` logs one WARN, when the mount is enabled, naming both this cause and the
alternative: a processor path that lacks the processor because it does not use the
`vertique-codegen-all` facade.

### Assuming the carrier component name tells you the protocol name

It does not, by design. `argument0`, `argument1`, ... is a positional Java identifier with no
relationship to the declared `@McpToolParam` name; the protocol name lives only in
`@JsonProperty(...)` and in the emitted `McpToolParameterMetadata` list. Do not pattern-match on
component names in generated-source tooling.

---

## Key Classes

### `McpToolProcessor`

The annotation processor entry point (`META-INF/services/javax.annotation.processing.Processor`).
It discovers `@McpTool` methods, validates declarations at compile time, emits one package-private
invoker per accepted tool, and emits `GeneratedMcpToolsModule` to multibind invokers and
descriptors. It always returns `false` from `process` so peer processors see unmodified elements.
Per-type opt-out is `@NoAutoWire`: a tool declaring type carrying it is skipped entirely — its tool
methods are not validated and get no invoker or module binding, so the application binds the type itself;
`-Avertique.codegen.package` pins the generated module package
(and therefore the single package every tool declaring type must live in).

---

## Module Dagger Bindings

None at processor scope. The processor's *output* — `GeneratedMcpToolsModule` — is the module the
application installs.

---

## Dependencies

| Artifact | Scope | Purpose |
|---|---|---|
| `vertique-codegen-core` | compile | `CodegenContext`, `TypeResolver`, `AnnotationMirrors`, `Diagnostics`, and the generated-name helpers |
| `vertique-mcp-core` | compile | `@McpTool` / `@McpToolParam`, and the `McpToolDescriptor`, `McpToolAccess`, `McpToolInvoker`, `McpPreparedToolCall` contracts the generated source implements |
| `vertique-core` | compile | `@JsonProfile` and `JsonProfileId` for effective-profile resolution and normalization |
| `vertique-security-core` | compile | `@RequiresAction` / `ActionRef`, from which the tool's access mode is derived, and `@RequiresPolicy` / `AccessPolicy` for typed policies |
| `vertique-sanitization` | compile | `dev.vertique.sanitization.processing.apt.ElementInvocationPolicies` and `InvocationPolicyConflictException`, the shared compile-time derivation of route and parameter policy chains; the generated invoker's `EffectiveInputPolicies.NONE` literal is emitted through a JavaPoet `ClassName` taken from the class literal |
| `com.palantir.javapoet:javapoet` | compile | Source emission |

Test-only dependencies: `vertique-codegen-test`, `jakarta.inject-api`, `jakarta.annotation-api`.
