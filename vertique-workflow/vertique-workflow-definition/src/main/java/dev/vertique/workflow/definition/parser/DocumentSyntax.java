// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.parser;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.dataformat.yaml.YAMLParser;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Inspect wire tokens before polymorphic binding can discard duplicates or coerce scalars. */
final class DocumentSyntax {
    private static final Pattern DECIMAL = Pattern.compile("-?(0|[1-9][0-9]*)");
    private final ArrayDeque<Set<String>> objects = new ArrayDeque<>();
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
    int inspect(JsonParser parser, boolean stored) throws IOException {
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
                else if (token != JsonToken.START_ARRAY) throw new IOException();
            } else if (steps && depth == STEP_OBJECT && step == null) {
                if (token == JsonToken.VALUE_STRING && "extension".equals(parser.getText())) throw new IOException();
            } else if (step != null) {
                step.accept(parser, token, depth);
            }
            if (token == JsonToken.START_OBJECT) objects.push(new HashSet<>());
            if (token.isStructStart()) depth++;
        }
        if (duplicate && extensions > 0) throw new IOException();
        return extensions;
    }

    /** The type discriminator can occur last, so defer applying the extension rules to object end. */
    private static final class Step {
        boolean extension;
        boolean valid = true;
        boolean inputs;

        void accept(JsonParser parser, JsonToken token, int depth) throws IOException {
            if (parser instanceof YAMLParser yaml && yaml.isCurrentAlias()) {
                if (depth == STEP_OBJECT && "type".equals(parser.currentName())) throw new IOException();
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
