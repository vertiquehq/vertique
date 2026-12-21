// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.parser;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.workflow.definition.schema.ExtensionStep;
import dev.vertique.workflow.definition.schema.WorkflowDefinitionDocument;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;

/**
 * Parses raw bytes into a {@link WorkflowDefinitionDocument} using the appropriate
 * {@link ObjectMapper} for the given {@link DocumentFormat}.
 *
 * <p>The parser performs structural deserialization only — it rejects unknown properties and null
 * primitives, but does not validate semantic correctness (id resolution, graph reachability, type
 * compatibility). Semantic validation is the responsibility of the downstream validator in the
 * {@code dev.vertique.workflow.definition.validator} package.
 *
 * <p>Instances are thread-safe after construction: the underlying mappers are shared and
 * thread-safe, and this class holds no mutable state.
 */
@Singleton
public class WorkflowDefinitionParser {

    private final WorkflowDefinitionMapperFactory mapperFactory;

    /**
     * Constructs a parser backed by the given mapper factory.
     *
     * @param mapperFactory factory providing the YAML and JSON mappers; must not be {@code null}
     */
    @Inject
    WorkflowDefinitionParser(WorkflowDefinitionMapperFactory mapperFactory) {
        this.mapperFactory = mapperFactory;
    }

    /**
     * Parses the given bytes as a workflow definition document in the specified format.
     *
     * <p>The format hint is supplied by the caller (typically from the document source's file
     * extension or content-type); it is never sniffed from the byte content.
     *
     * @param bytes  raw bytes of the definition document; must not be {@code null}
     * @param format the serialization format of the bytes; must not be {@code null}
     * @return the deserialized document; never {@code null}
     * @throws WorkflowDefinitionParseException if Jackson cannot deserialize the bytes (unknown
     *         step type, unknown property, missing required field, null for a primitive, etc.)
     */
    public WorkflowDefinitionDocument parse(byte[] bytes, DocumentFormat format) {
        return read(bytes, format, false);
    }

    /**
     * INTERNAL framework seam for a checked store row. Only built-ins may use legacy duplicate binding.
     * @param source checked source from the durable loader
     * @return the parsed model
     */
    public WorkflowDefinitionDocument parseStored(
            dev.vertique.workflow.definition.service.DocumentDefinitionLoader.CheckedSource source) {
        var document = source.document();
        return read(
                document.document().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                DocumentFormat.valueOf(document.documentFormat()),
                true);
    }

    private WorkflowDefinitionDocument read(byte[] bytes, DocumentFormat format, boolean stored) {
        ObjectMapper mapper = selectMapper(format);
        byte[] source = bytes.clone();
        int expected = parseStage(
                mapper, source, format, parser -> new DocumentSyntax().inspect(parser, stored, source, mapperFactory));
        return parseStage(mapper, source, format, binding -> {
            var document = mapper.readValue(binding, WorkflowDefinitionDocument.class);
            if (document == null) throw new IOException();
            int actual = 0;
            if (document.steps() != null) {
                for (var step : document.steps()) {
                    if (step == null) throw new IOException();
                    if (step instanceof ExtensionStep) actual++;
                }
            }
            if (actual != expected) throw new IOException();
            return document;
        });
    }

    @FunctionalInterface
    private interface Stage<T> {
        T read(JsonParser parser) throws IOException;
    }

    private static <T> T parseStage(ObjectMapper mapper, byte[] source, DocumentFormat format, Stage<T> stage) {
        try (var parser = mapper.getFactory().createParser(source)) {
            try {
                return stage.read(parser);
            } catch (IOException | RuntimeException invalid) {
                JsonLocation location = invalid instanceof JacksonException jackson ? jackson.getLocation() : null;
                if (location == null || location.getLineNr() < 1) location = parser.currentTokenLocation();
                if (location == null || location.getLineNr() < 1) location = parser.currentLocation();
                throw failure(format, location);
            }
        } catch (IOException invalid) {
            throw failure(format, null);
        }
    }

    private static WorkflowDefinitionParseException failure(DocumentFormat format, JsonLocation location) {
        String at = location == null ? "" : " at line " + location.getLineNr() + ", column " + location.getColumnNr();
        return new WorkflowDefinitionParseException("Invalid workflow definition (" + format + ")" + at, null);
    }

    // --- Private helpers ---

    /**
     * Returns the mapper appropriate for the given format.
     *
     * @param format the desired format
     * @return the corresponding mapper
     */
    private ObjectMapper selectMapper(DocumentFormat format) {
        return switch (format) {
            case YAML -> mapperFactory.yamlMapper();
            case JSON -> mapperFactory.jsonMapper();
        };
    }
}
