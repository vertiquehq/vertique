// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

/**
 * Neutral, runtime metadata SPI that codegen-generated code implements and consumes, plus the lookup
 * that finds and loads a generated companion class for its origin type.
 *
 * <p>This package owns a <em>provider-neutral</em> runtime home for method and parameter metadata.
 * Generated code (e.g. AOP proxies, event publishers) emits implementations of these interfaces and
 * other generated/runtime code consumes them, without either side depending on a specific
 * cross-cutting concern. The package references no AOP or event type — that neutrality is
 * load-bearing and lets multiple concerns share one metadata contract.
 *
 * <p>Each interface splits its surface into two groups:
 * <ul>
 *   <li>The <strong>constant-only core accessors</strong> are the <em>reflection-free guarantee</em>:
 *       a generated implementation returns compile-time-captured constants and never reflects at
 *       call time. Annotation lookups are backed by generated annotation-literals rather than
 *       {@code Method#getAnnotation}.
 *   <li>{@link dev.vertique.core.codegen.MethodMetadata#asMethod()} and
 *       {@link dev.vertique.core.codegen.ParameterMetadata#genericType()} remain opt-in reflective
 *       accessors. Generated method metadata supplies {@link
 *       dev.vertique.core.codegen.MethodMetadata#genericReturnType()} as a reflection-free
 *       {@link java.lang.reflect.Type} graph; reflection-backed metadata may still derive it from a
 *       live method.
 * </ul>
 *
 * <h2>Key types</h2>
 * <ul>
 *   <li>{@link dev.vertique.core.codegen.MethodMetadata} — runtime metadata view of a method.
 *   <li>{@link dev.vertique.core.codegen.ParameterMetadata} — runtime metadata view of a method
 *       parameter.
 *   <li>{@link dev.vertique.core.codegen.Generated} — the class-file marker generators stamp on the
 *       code they write.
 *   <li>{@link dev.vertique.core.codegen.GeneratedNames} — derives the name of the companion class a
 *       generator emits for an origin type.
 *   <li>{@link dev.vertique.core.codegen.GeneratedCompanions} — loads and instantiates that companion
 *       class.
 * </ul>
 */
package dev.vertique.core.codegen;
