// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.openapi.docs.fixture.responses.it;

import dev.vertique.rest.core.application.RestApplication;
import dev.vertique.rest.openapi.docs.ApiDocs;
import dev.vertique.security.authz.AccessPolicy;
import jakarta.annotation.security.PermitAll;

/**
 * The documented application {@code wrappers} at {@code /api}, listing {@link WrapperResource}: its
 * operations return Vert.x's {@code JsonObject}, a plain map and a record holding the wrappers. Its
 * document is public.
 */
@ApiDocs(policy = WrapperApi.PublicDocsPolicy.class)
@RestApplication(name = WrapperApi.NAME, path = WrapperApi.PATH, resources = WrapperResource.class)
public interface WrapperApi {

    /** The application's name, which also names its document. */
    String NAME = "wrappers";

    /** The application's path. */
    String PATH = "/api";

    /** Anyone may read the document. */
    @PermitAll
    public interface PublicDocsPolicy extends AccessPolicy {}
}
