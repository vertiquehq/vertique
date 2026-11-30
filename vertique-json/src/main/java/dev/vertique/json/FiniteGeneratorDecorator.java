// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerationException;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.util.JsonGeneratorDecorator;
import com.fasterxml.jackson.core.util.JsonGeneratorDelegate;
import com.fasterxml.jackson.databind.JsonMappingException;
import java.io.IOException;
import java.math.BigDecimal;

/**
 * The {@code vertique-strict} generator decorator: every generator the profile's factory creates refuses to write a
 * non-finite {@code double} or {@code float} and a {@link BigDecimal} beyond the decimal write bound.
 *
 * <p>Checking at the generator covers every position at once — typed fields, boxed values, collections, maps,
 * untyped values, JSON trees and the Vert.x JSON types. {@link JsonGenerator#writeArray(double[], int, int)} gets
 * its own check because Jackson's {@code double[]} serializer writes through it and bypasses
 * {@link JsonGenerator#writeNumber(double)}. A {@link BigDecimal} written directly, as a tree's decimal node does,
 * is held to the same bound as {@link BigDecimalPlainNumberSerializer}, computed without building its plain form.
 *
 * <p>Failure messages name the rule, never the value.
 */
final class FiniteGeneratorDecorator implements JsonGeneratorDecorator {

    /** The value-free message of a non-finite write. */
    static final String NON_FINITE_MESSAGE =
            "Refused to write a non-finite floating-point number: the strict profile writes finite numbers only";

    @Override
    public JsonGenerator decorate(JsonFactory factory, JsonGenerator generator) {
        return new FiniteGenerator(generator);
    }

    /**
     * The checking generator. It does not delegate the object and tree copy methods, so a nested
     * {@code writeObject} or {@code writeTree} serializes through this generator and keeps the checks.
     */
    private static final class FiniteGenerator extends JsonGeneratorDelegate {

        FiniteGenerator(JsonGenerator delegate) {
            super(delegate, false);
        }

        @Override
        public void writeNumber(double v) throws IOException {
            requireFinite(Double.isFinite(v));
            super.writeNumber(v);
        }

        @Override
        public void writeNumber(float v) throws IOException {
            requireFinite(Float.isFinite(v));
            super.writeNumber(v);
        }

        @Override
        public void writeNumber(BigDecimal v) throws IOException {
            if (v != null && !DecimalBound.withinWriteBound(v)) {
                throw JsonMappingException.from(this, DecimalBound.writeMessage(v));
            }
            super.writeNumber(v);
        }

        @Override
        public void writeArray(double[] array, int offset, int length) throws IOException {
            if (array != null) {
                int end = Math.min(array.length, offset + length);
                for (int i = Math.max(0, offset); i < end; i++) {
                    requireFinite(Double.isFinite(array[i]));
                }
            }
            super.writeArray(array, offset, length);
        }

        private void requireFinite(boolean finite) throws JsonGenerationException {
            if (!finite) {
                throw new JsonGenerationException(NON_FINITE_MESSAGE, this);
            }
        }
    }
}
