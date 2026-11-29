// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The {@code vertique-strict} untyped deserializer for {@code Object}, {@code Serializable} and {@code Comparable}
 * targets: a {@link TreeBackedObjectDeserializer} reading through the {@link BoundedTreeDeserializer}, so every
 * decimal is checked against {@link DecimalBound}, binds as an exact {@link java.math.BigDecimal} with its scale,
 * and no read recurses with depth.
 */
final class BoundedUntypedObjectDeserializer extends TreeBackedObjectDeserializer {

    private static final long serialVersionUID = 1L;

    /** Creates the deserializer. */
    BoundedUntypedObjectDeserializer() {
        super(BoundedTreeDeserializer.forType(JsonNode.class));
    }
}
