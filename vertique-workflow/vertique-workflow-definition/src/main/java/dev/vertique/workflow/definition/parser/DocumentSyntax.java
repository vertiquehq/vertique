// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.parser;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.dataformat.yaml.YAMLParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.events.AliasEvent;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.events.NodeEvent;
import org.yaml.snakeyaml.events.ScalarEvent;

/** Inspect wire tokens before polymorphic binding can discard duplicates or coerce scalars. */
final class DocumentSyntax {
    private static final Pattern DECIMAL = Pattern.compile("-?(0|[1-9][0-9]*)");
    private final ArrayDeque<Set<String>> objects = new ArrayDeque<>();

    private record Selector(String name, int line, int column) {}

    private final Set<Selector> selectorAliases = new HashSet<>();
    private boolean duplicate;
    private boolean steps;
    // A step sits inside the root object and the steps array. Its input and exit maps
    // are one level deeper. Inspect every occurrence, even if a later key shadows it.
    private static final int STEPS_ARRAY = 2;
    private static final int STEP_OBJECT = 3;
    private static final int LITERAL_MAP = 4;
    private int depth;
    private int extensions;
    private Step step;

    /** Return the number of literal extension requests. The bound document must agree. */
    int inspect(JsonParser parser, boolean stored, byte[] source, WorkflowDefinitionMapperFactory mappers)
            throws IOException {
        JsonToken token;
        while ((token = parser.nextToken()) != null) {
            if (token == JsonToken.FIELD_NAME) {
                if (!objects.peek().add(parser.currentName())) {
                    duplicate = true;
                    if (!stored) throw new IOException();
                }
                continue;
            }
            if (token.isStructEnd()) {
                depth--;
                if (token == JsonToken.END_OBJECT) objects.pop();
                if (depth == STEPS_ARRAY && step != null) {
                    if (step.extension) {
                        if (!step.valid) throw new IOException();
                        extensions++;
                    }
                    step = null;
                }
                if (depth == 1) steps = false;
                if (depth == 0) break;
                continue;
            }
            if (depth == 1 && "steps".equals(parser.currentName())) {
                steps = token == JsonToken.START_ARRAY;
            } else if (steps && depth == STEPS_ARRAY) {
                // Jackson also accepts native YAML type tags and [type, body] wrappers
                // for older built-ins. An extension must use the literal object form.
                if ("extension".equals(parser.getTypeId())) throw new IOException();
                if (token == JsonToken.START_OBJECT) step = new Step();
                else if (token != JsonToken.START_ARRAY && !(stored && token == JsonToken.VALUE_NULL))
                    throw new IOException();
            } else if (steps && depth == STEP_OBJECT && step == null) {
                if (token == JsonToken.VALUE_STRING) {
                    checkSelector(parser);
                    if ("extension".equals(parser.getText())) throw new IOException();
                }
            } else if (step != null) {
                if (depth == STEP_OBJECT && "type".equals(parser.currentName())) checkSelector(parser);
                step.accept(parser, token, depth);
            }
            if (token == JsonToken.START_OBJECT) objects.push(new HashSet<>());
            if (token.isStructStart()) depth++;
        }
        if (duplicate && extensions > 0) throw new IOException();
        if (!selectorAliases.isEmpty()) checkAnchors(source, mappers);
        return extensions;
    }

    private void checkSelector(JsonParser parser) throws IOException {
        if (parser instanceof YAMLParser yaml && yaml.isCurrentAlias()) {
            String name = parser.getText();
            if ("extension".equals(name)) throw new IOException();
            var at = parser.currentTokenLocation();
            selectorAliases.add(new Selector(name, at.getLineNr(), at.getColumnNr()));
        }
    }

    // Jackson exposes an alias as its name but omits the anchor on a scalar.
    // Only for aliased selectors, compare names with the original YAML events.
    // Never compose the document, expand a reference or change the bytes bound by Jackson.
    private void checkAnchors(byte[] source, WorkflowDefinitionMapperFactory mappers) throws IOException {
        var matching = new HashSet<String>();
        var reader = new InputStreamReader(new ByteArrayInputStream(source), StandardCharsets.UTF_8);
        for (var event : new Yaml(mappers.yamlOptions()).parse(reader)) {
            if (event.getEventId() == Event.ID.DocumentEnd) break;
            if (!(event instanceof NodeEvent node) || node.getAnchor() == null) continue;
            String name = node.getAnchor();
            if (node instanceof AliasEvent) {
                // Check the declaration in effect at this selector, ignoring unrelated uses.
                var at = node.getStartMark();
                var selector = new Selector(name, at.getLine() + 1, at.getColumn() + 1);
                if (selectorAliases.remove(selector) && !matching.contains(name)) throw new IOException();
            } else if (node instanceof ScalarEvent scalar && name.equals(scalar.getValue())) {
                matching.add(name);
            } else {
                matching.remove(name);
            }
        }
        if (!selectorAliases.isEmpty()) throw new IOException();
    }

    /** The type discriminator can occur last, so defer applying the extension rules to object end. */
    private static final class Step {
        boolean extension;
        boolean valid = true;
        boolean inputs;

        void accept(JsonParser parser, JsonToken token, int depth) throws IOException {
            if (parser instanceof YAMLParser yaml && yaml.isCurrentAlias()) {
                valid = false;
            }
            if (depth == STEP_OBJECT) {
                String field = parser.currentName();
                if ("type".equals(field) && "extension".equals(parser.getText())) extension = true;
                inputs = "inputs".equals(field);
                valid &= switch (field) {
                    case "type", "kind", "id" -> token == JsonToken.VALUE_STRING;
                    case "version" -> integer(parser, token);
                    case "inputs", "exits" -> token == JsonToken.START_OBJECT;
                    default -> false;
                };
            } else if (depth == LITERAL_MAP) {
                valid &= token == JsonToken.VALUE_STRING || inputs && (token.isBoolean() || integer(parser, token));
            }
        }

        private static boolean integer(JsonParser parser, JsonToken token) throws IOException {
            return token == JsonToken.VALUE_NUMBER_INT
                    && DECIMAL.matcher(parser.getText()).matches();
        }
    }
}
