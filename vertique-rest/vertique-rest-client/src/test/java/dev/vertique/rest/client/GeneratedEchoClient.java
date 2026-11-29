// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.client;

import io.vertx.core.Future;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;

/**
 * Client interface with a hand-written generated-proxy stand-in
 * ({@code GeneratedEchoClient_RestClientProxy}) that dispatches a body for real, so a test can
 * compare the generated-proxy path with the JDK reflective proxy path of the same definition.
 */
@RestClient(name = "echo-client")
@Path("/echo")
@Consumes("application/json")
@Produces("application/json")
interface GeneratedEchoClient {

    /**
     * Posts the record and returns the echoed record.
     *
     * @param body the record to send
     * @return the echoed record
     */
    @POST
    Future<RestClientProfilePrecedenceTest.Rec> echo(RestClientProfilePrecedenceTest.Rec body);
}
