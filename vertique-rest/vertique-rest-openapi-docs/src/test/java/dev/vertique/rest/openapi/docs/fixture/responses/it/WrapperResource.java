// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.openapi.docs.fixture.responses.it;

import dev.vertique.rest.openapi.docs.fixture.responses.dto.WrapperView;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import java.util.List;
import java.util.Map;

/**
 * The resource {@value #ROUTE} of {@link WrapperApi}: one operation per response shape, each named
 * for its method.
 */
@Path(WrapperResource.ROUTE)
public class WrapperResource {

    /** The resource path, relative to the mount. */
    public static final String ROUTE = "/wrappers";

    /** The path of {@link #object}, relative to the resource. */
    public static final String OBJECT_PATH = "/object";

    /** The path of {@link #map}, relative to the resource. */
    public static final String MAP_PATH = "/map";

    /** The path of {@link #view}, relative to the resource. */
    public static final String VIEW_PATH = "/view";

    /** Creates the resource. */
    public WrapperResource() {}

    /**
     * Handles {@code GET /wrappers/object}.
     *
     * @return a Vert.x JSON object
     */
    @GET
    @Path(OBJECT_PATH)
    public Future<JsonObject> object() {
        return Future.succeededFuture(new JsonObject().put("k", "v"));
    }

    /**
     * Handles {@code GET /wrappers/map}.
     *
     * @return a plain map
     */
    @GET
    @Path(MAP_PATH)
    public Future<Map<String, Object>> map() {
        return Future.succeededFuture(Map.of("k", "v"));
    }

    /**
     * Handles {@code GET /wrappers/view}.
     *
     * @return a record holding the wrappers and the plain containers
     */
    @GET
    @Path(VIEW_PATH)
    public Future<WrapperView> view() {
        return Future.succeededFuture(new WrapperView(new JsonObject(), new JsonArray(), Map.of(), List.of()));
    }
}
