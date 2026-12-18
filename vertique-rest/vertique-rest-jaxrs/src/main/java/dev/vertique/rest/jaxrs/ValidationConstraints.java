// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import dev.vertique.rest.core.ValidationErrorDetail;
import dev.vertique.rest.core.ValidationProblemDetail;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Translates known constraint metadata only when the default mapper builds the HTTP body. */
final class ValidationConstraints {
    private static final Set<String> SCALAR_KEYWORDS = Set.of(
            "minimum",
            "maximum",
            "exclusiveMinimum",
            "exclusiveMaximum",
            "minLength",
            "maxLength",
            "minItems",
            "maxItems",
            "format",
            "type");

    private ValidationConstraints() {}

    static ValidationProblemDetail problem(String message, List<ValidationErrorDetail> errors) {
        return ValidationProblemDetail.of(
                message, errors.stream().map(ValidationConstraints::normalize).toList());
    }

    private static ValidationErrorDetail normalize(ValidationErrorDetail error) {
        Map<String, Object> args = error.args() == null ? Map.of() : error.args();
        String type = error.type();
        // Inspectors supply regexp independently of an application's classification override.
        if (args.containsKey("regexp") || "pattern".equals(type)) {
            var safe = new LinkedHashMap<>(args);
            safe.remove("regexp");
            if ("pattern".equals(type)) {
                safe.remove("pattern");
            }
            error = new ValidationErrorDetail(
                    error.pointer(),
                    error.parameter(),
                    "email".equals(type) ? "must be a valid email address" : "must match the required pattern",
                    error.location(),
                    type,
                    safe.isEmpty() ? null : safe);
            args = safe;
        }
        if (type == null) {
            return error;
        }
        // The schema gate uses {keyword: true} when it cannot resolve the declared constraint.
        if (args.size() == 1 && Boolean.TRUE.equals(args.get(type)) && SCALAR_KEYWORDS.contains(type)) {
            error = new ValidationErrorDetail(
                    error.pointer(), error.parameter(), "is invalid", error.location(), type, null);
            args = Map.of();
        }
        return switch (type) {
            case "min", "max" -> beanBound(error, args);
            case "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum" -> schemaBound(error, args);
            case "minLength", "maxLength", "minItems", "maxItems" ->
                args.get(type) instanceof Number limit && args.size() == 1
                        ? error.withArgs(Map.of("value", limit))
                        : error;
            case "email" -> args.isEmpty() ? error.withType("format").withArgs(Map.of("format", "email")) : error;
            default -> error;
        };
    }

    private static ValidationErrorDetail beanBound(ValidationErrorDetail error, Map<String, Object> args) {
        Object value = args.get("value");
        boolean inclusive;
        if (args.size() == 1 && value instanceof Number) {
            inclusive = true;
        } else if (args.size() == 2 && args.get("inclusive") instanceof Boolean flag) {
            inclusive = flag;
            if (value == null) {
                value = args.get(error.type());
                if (!(value instanceof Number)) {
                    return error;
                }
            } else if (value instanceof String text) {
                try {
                    new BigDecimal(text);
                } catch (NumberFormatException invalid) {
                    return error;
                }
            } else if (!(value instanceof Number)) {
                return error;
            }
        } else {
            return error;
        }
        return error.withType("min".equals(error.type()) ? "minimum" : "maximum")
                .withArgs(Map.of("value", value, "inclusive", inclusive));
    }

    private static ValidationErrorDetail schemaBound(ValidationErrorDetail error, Map<String, Object> args) {
        String keyword = error.type();
        boolean exclusive = keyword.startsWith("exclusive");
        String type = keyword.equals("minimum") || keyword.equals("exclusiveMinimum") ? "minimum" : "maximum";
        if (exclusive && args.isEmpty()) {
            return error.withType(type).withArgs(Map.of("inclusive", false));
        }
        if (args.size() != 1 || !(args.get(keyword) instanceof Number value)) {
            return error;
        }
        return error.withType(type).withArgs(Map.of("value", value, "inclusive", !exclusive));
    }

    /** A size pair alone says neither what was measured nor which of two active limits failed. */
    static ValidationErrorDetail size(ValidationErrorDetail error, Class<?> parameterType) {
        Map<String, Object> args = error.args();
        if (!"size".equals(error.type())
                || args == null
                || args.size() != 2
                || !(args.get("min") instanceof Integer min)
                || !(args.get("max") instanceof Integer max)
                || min < 0
                || max < min
                || (min > 0) == (max < Integer.MAX_VALUE)) {
            return error;
        }
        String unit;
        if (CharSequence.class.isAssignableFrom(parameterType)) {
            unit = "Length";
        } else if (parameterType.isArray() || Collection.class.isAssignableFrom(parameterType)) {
            unit = "Items";
        } else {
            return error;
        }
        return error.withType((min > 0 ? "min" : "max") + unit).withArgs(Map.of("value", min > 0 ? min : max));
    }
}
