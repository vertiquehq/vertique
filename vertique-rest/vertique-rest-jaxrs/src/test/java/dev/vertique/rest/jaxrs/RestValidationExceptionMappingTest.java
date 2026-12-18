// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.vertique.core.validation.BeanValidationException;
import dev.vertique.core.validation.ViolationDetail;
import dev.vertique.rest.core.RestValidationException;
import dev.vertique.rest.core.ValidationErrorDetail;
import dev.vertique.rest.core.ValidationProblemDetail;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies the parity guarantee that a {@link RestValidationException} — the exception the
 * web-validation gate fails the request with — is mapped by the framework's default exception mapper
 * to a 400 {@code application/problem+json} response whose body carries the structured field errors.
 *
 * <p>This exercises {@link RestModule#defaultExceptionMapper()} directly (the same package-private
 * factory the runtime wires), so the assertion runs end-to-end through the production mapping path
 * rather than against a hand-built {@link ValidationProblemDetail}.
 */
class RestValidationExceptionMappingTest {

    @Test
    @DisplayName("RestValidationException maps to 400 application/problem+json with an errors array")
    void restValidationExceptionMapsTo400ProblemDetail() {
        DefaultExceptionMapper mapper = RestModule.defaultExceptionMapper();
        RestValidationException ex = new RestValidationException(
                "Request validation failed",
                List.of(new ValidationErrorDetail("/name", null, "is required", "body", "required", null)));

        Response response = mapper.toResponse(ex);

        assertEquals(400, response.getStatus());
        assertEquals("application/problem+json", response.getMediaType().toString());
        ValidationProblemDetail problem = assertInstanceOf(ValidationProblemDetail.class, response.getEntity());
        assertFalse(problem.errors().isEmpty(), "the problem body must carry at least one error entry");
        assertEquals("/name", problem.errors().get(0).pointer());
    }

    @ParameterizedTest
    @CsvSource({
        "minimum, minimum, true",
        "maximum, maximum, true",
        "exclusiveMinimum, minimum, false",
        "exclusiveMaximum, maximum, false"
    })
    @DisplayName("Schema bounds expose their value and whether equality is allowed")
    void mapsSchemaBounds(String keyword, String type, boolean inclusive) {
        ValidationErrorDetail raw =
                new ValidationErrorDetail("/amount", null, "invalid", "body", keyword, Map.of(keyword, 5));

        ValidationErrorDetail error = render(raw);

        assertEquals(
                new ValidationErrorDetail(
                        "/amount", null, "invalid", "body", type, Map.of("value", 5, "inclusive", inclusive)),
                error);
    }

    @ParameterizedTest
    @ValueSource(strings = {"minLength", "maxLength", "minItems", "maxItems"})
    @DisplayName("Length and item bounds have one value and keep the query parameter")
    void mapsScalarLimits(String keyword) {
        ValidationErrorDetail raw =
                new ValidationErrorDetail(null, "ids", "invalid", "query", keyword, Map.of(keyword, 2));

        ValidationErrorDetail error = render(raw);

        assertEquals(new ValidationErrorDetail(null, "ids", "invalid", "query", keyword, Map.of("value", 2)), error);
    }

    @Test
    @DisplayName("Bean constraints use the same bounds and formats without exposing regular expressions")
    void mapsBeanConstraints() {
        BeanValidationException exception = new BeanValidationException(
                "invalid",
                List.of(
                        new ViolationDetail("a", "invalid", "min", Map.of("value", 1L)),
                        new ViolationDetail("b", "invalid", "max", Map.of("value", "2.50", "inclusive", false)),
                        new ViolationDetail("c", "invalid", "min", Map.of("min", 0, "inclusive", false)),
                        new ViolationDetail("d", "invalid", "max", Map.of("max", 0, "inclusive", true)),
                        new ViolationDetail("e", "invalid", "email", null),
                        new ViolationDetail("f", "must match ^private$", "email", Map.of("regexp", "^private$"))));

        Response response = RestModule.defaultExceptionMapper().toResponse(exception);

        ValidationProblemDetail problem = assertInstanceOf(ValidationProblemDetail.class, response.getEntity());
        assertEquals(
                List.of(
                        unlocated("minimum", Map.of("value", 1L, "inclusive", true)),
                        unlocated("maximum", Map.of("value", "2.50", "inclusive", false)),
                        unlocated("minimum", Map.of("value", 0, "inclusive", false)),
                        unlocated("maximum", Map.of("value", 0, "inclusive", true)),
                        unlocated("format", Map.of("format", "email")),
                        new ValidationErrorDetail(
                                null,
                                null,
                                "must be a valid email address",
                                null,
                                "format",
                                Map.of("format", "email"))),
                problem.errors());
    }

    @Test
    @DisplayName("A bean pattern violation exposes neither regexp metadata nor an interpolated expression")
    void omitsBeanPattern() {
        BeanValidationException exception = new BeanValidationException(
                "invalid",
                List.of(new ViolationDetail("name", "must match ^private$", "pattern", Map.of("regexp", "^private$"))));

        Response response = RestModule.defaultExceptionMapper().toResponse(exception);

        ValidationProblemDetail problem = assertInstanceOf(ValidationProblemDetail.class, response.getEntity());
        ValidationErrorDetail error = problem.errors().getFirst();
        assertEquals("pattern", error.type());
        assertNull(error.args());
        assertFalse(error.detail().contains("^private$"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"size", "length", "customLimit"})
    @DisplayName("An ambiguous range or custom constraint keeps its original metadata")
    void keepsUnresolvedRanges(String type) {
        ValidationErrorDetail raw =
                new ValidationErrorDetail("/name", null, "invalid", "body", type, Map.of("min", 2, "max", 7));

        assertEquals(raw, render(raw));
    }

    @ParameterizedTest
    @ValueSource(strings = {"minimum", "maxLength", "format"})
    @DisplayName("A strict schema failure without arguments supplies no guessed value")
    void keepsMissingArgumentsAbsent(String keyword) {
        ValidationErrorDetail raw = new ValidationErrorDetail("/name", null, "invalid", "body", keyword, null);

        assertEquals(raw, render(raw));
    }

    @ParameterizedTest
    @MethodSource("customConstraints")
    @DisplayName("An incomplete or custom argument shape keeps its original type and arguments")
    void preservesCustomArguments(ValidationErrorDetail raw) {
        assertEquals(raw, render(raw));
    }

    private static Stream<ValidationErrorDetail> customConstraints() {
        return Stream.of(
                unlocated("min", Map.of("min", 0)),
                unlocated("min", Map.of("value", "custom")),
                unlocated("max", Map.of("value", 3, "unit", "kg")),
                unlocated("min", Map.of("value", 1, "inclusive", "false")),
                unlocated("email", Map.of("reason", "blocked_domain")));
    }

    @ParameterizedTest
    @CsvSource({
        "minimum, must be at least true",
        "exclusiveMaximum, must be less than true",
        "minLength, must have a minimum length of true",
        "maxLength, must have a maximum length of true",
        "format, must have format true",
        "type, must be of type true"
    })
    @DisplayName("An unresolved schema keyword marker supplies neither a value nor a misleading message")
    void omitsSchemaPlaceholders(String keyword, String detail) {
        ValidationErrorDetail raw =
                new ValidationErrorDetail("/name", null, detail, "body", keyword, Map.of(keyword, true));

        ValidationErrorDetail error = render(raw);

        String type = keyword.equals("exclusiveMaximum") ? "maximum" : keyword;
        Map<String, Object> args = keyword.equals("exclusiveMaximum") ? Map.of("inclusive", false) : null;
        assertEquals(new ValidationErrorDetail("/name", null, "is invalid", "body", type, args), error);
    }

    @Test
    @DisplayName("An exclusive bound without a value still rules out equality")
    void keepsExclusivityWithoutGuessingTheBound() {
        ValidationErrorDetail raw =
                new ValidationErrorDetail("/amount", null, "invalid", "body", "exclusiveMinimum", null);

        assertEquals(
                new ValidationErrorDetail("/amount", null, "invalid", "body", "minimum", Map.of("inclusive", false)),
                render(raw));
    }

    @Test
    @DisplayName("A custom constraint keeps its own arguments while hiding an interpolated regexp")
    void removesRegexpFromCustomConstraint() {
        BeanValidationException exception = new BeanValidationException(
                "invalid",
                List.of(new ViolationDetail(
                        "code", "must match ^private$", "sku", Map.of("regexp", "^private$", "other", 42))));

        Response response = RestModule.defaultExceptionMapper().toResponse(exception);

        ValidationProblemDetail problem = assertInstanceOf(ValidationProblemDetail.class, response.getEntity());
        ValidationErrorDetail error = problem.errors().getFirst();
        assertEquals("sku", error.type());
        assertEquals(Map.of("other", 42), error.args());
        assertFalse(error.detail().isBlank());
        assertFalse(error.detail().contains("^private$"));
    }

    private static ValidationErrorDetail unlocated(String type, Map<String, Object> args) {
        return new ValidationErrorDetail(null, null, "invalid", null, type, args);
    }

    private static ValidationErrorDetail render(ValidationErrorDetail raw) {
        RestValidationException exception = new RestValidationException("invalid", List.of(raw));
        Response response = RestModule.defaultExceptionMapper().toResponse(exception);
        ValidationProblemDetail problem = assertInstanceOf(ValidationProblemDetail.class, response.getEntity());
        assertEquals(1, problem.errors().size());
        return problem.errors().getFirst();
    }
}
