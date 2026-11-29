// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.openapi.docs.fixture.responses.dto;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.List;
import java.util.Map;

/**
 * An output record holding Vert.x's two JSON wrappers beside the plain containers they stand for, so
 * a published component can be compared member by member.
 *
 * @param o the wrapper object
 * @param a the wrapper array
 * @param m the plain map the wrapper object stands for
 * @param l the plain list the wrapper array stands for
 */
public record WrapperView(JsonObject o, JsonArray a, Map<String, Object> m, List<Object> l) {}
