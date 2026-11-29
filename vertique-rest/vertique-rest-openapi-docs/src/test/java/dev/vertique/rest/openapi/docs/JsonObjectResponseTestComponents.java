// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.openapi.docs;

import dagger.BindsInstance;
import dagger.Component;
import dev.vertique.config.parser.ConfigParsingModule;
import dev.vertique.core.VertxConfig;
import dev.vertique.rest.core.router.HttpVerticle;
import dev.vertique.rest.jaxrs.RestModule;
import dev.vertique.rest.openapi.docs.fixture.DocsTestSupportModule;
import dev.vertique.rest.openapi.docs.fixture.disclosure.sources.DisclosureSourceModules;
import dev.vertique.rest.openapi.docs.fixture.responses.it.WrapperApplicationModule;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Singleton;

/** The Dagger component of the Vert.x JSON wrapper response integration test. */
final class JsonObjectResponseTestComponents {

    private JsonObjectResponseTestComponents() {}

    /** The application {@code wrappers}, served with {@code web-validation}. */
    @Singleton
    @Component(
            modules = {
                RestModule.class,
                OpenApiDocsModule.class,
                ConfigParsingModule.class,
                DocsTestSupportModule.class,
                DisclosureSourceModules.Canonical.class,
                WrapperApplicationModule.class
            })
    interface WrapperComponent {

        /**
         * Creates a new {@link HttpVerticle} of this component.
         *
         * @return a new verticle
         */
        HttpVerticle httpVerticle();

        /** Factory taking the application configuration. */
        @Component.Factory
        interface ComponentFactory {

            /**
             * Creates the component.
             *
             * @param config the application configuration
             * @return the component
             */
            WrapperComponent create(@BindsInstance @VertxConfig JsonObject config);
        }
    }
}
