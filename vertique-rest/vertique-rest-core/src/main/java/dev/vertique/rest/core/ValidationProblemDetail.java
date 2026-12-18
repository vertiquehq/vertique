// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.core;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Singular;
import lombok.experimental.Accessors;
import lombok.experimental.FieldDefaults;
import lombok.experimental.SuperBuilder;

/**
 * RFC 9457 Problem Details body for structured validation errors.
 *
 * <p>Extends {@link ProblemDetail} with an {@code errors} array that lists
 * each field-level validation failure as a {@link ValidationErrorDetail}.
 * Use the {@link #of(String, List)} factory method to create a standard 400 response.
 *
 * <p>Example JSON output:
 * <pre>{@code
 * {
 *   "type": "about:blank",
 *   "title": "Bad Request",
 *   "status": 400,
 *   "code": "VALIDATION_FAILED",
 *   "detail": "Request validation failed",
 *   "instance": "urn:uuid:5f1c3e0a-7b6d-4c1e-9d3a-2b8e4a7c9f10",
 *   "errors": [
 *     { "pointer": "/name", "detail": "must not be blank", "location": "body", "type": "required" },
 *     { "parameter": "page", "detail": "must be greater than or equal to 1", "location": "query", "type": "min" }
 *   ]
 * }
 * }</pre>
 */
@Getter
@SuperBuilder(toBuilder = true)
@Accessors(fluent = true)
@EqualsAndHashCode(callSuper = true)
@FieldDefaults(level = lombok.AccessLevel.PRIVATE, makeFinal = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY, getterVisibility = JsonAutoDetect.Visibility.NONE)
public class ValidationProblemDetail extends ProblemDetail {

    /** The list of individual field-level validation failures. */
    @Singular
    List<ValidationErrorDetail> errors;

    @Override
    protected boolean hasTypedMember(String name) {
        return "errors".equals(name) && errors != null || super.hasTypedMember(name);
    }

    /**
     * Creates a {@link ValidationProblemDetail} for a 400 Bad Request response with
     * the given detail message and field errors.
     *
     * @param detail the overall validation failure message
     * @param errors the list of individual field-level failures
     * @return a fully populated {@link ValidationProblemDetail} with status 400
     */
    public static ValidationProblemDetail of(String detail, List<ValidationErrorDetail> errors) {
        return ValidationProblemDetail.builder()
                .type("about:blank")
                .title("Bad Request")
                .status(400)
                .code("VALIDATION_FAILED")
                .detail(detail)
                .errors(errors)
                .build();
    }
}
