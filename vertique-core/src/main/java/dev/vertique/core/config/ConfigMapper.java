// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.config;

import static java.lang.annotation.RetentionPolicy.RUNTIME;

import jakarta.inject.Qualifier;
import java.lang.annotation.Retention;

/**
 * Dagger {@link Qualifier} marking the {@code JsonProfileCodec} an application supplies to customize
 * config parsing.
 *
 * <p>When present, the framework re-layers its mandatory modules and lenient policy over the
 * profile's mapper (it never replaces them) and uses the result as the config mapper backing the
 * injected {@link ConfigParser}. The qualified profile is therefore <strong>dedicated to and owned
 * by config parsing</strong>: the framework finalizes its mapper in place before first use, so the
 * profile must not also be registered as an application profile or shared for other purposes.
 *
 * <p>The override is bound through {@code @BindsOptionalOf}; absent any application-supplied
 * {@code @ConfigMapper} profile, the framework uses its lenient default. A leftover
 * {@code @ConfigMapper ObjectMapper} binding from before the qualified type changed fails the
 * parser's provision with a migration message.
 */
@Qualifier
@Retention(RUNTIME)
public @interface ConfigMapper {}
