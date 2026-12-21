// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.extension;

/** Immutable validated arguments. Missing or mistyped getters throw IllegalArgumentException. */
public interface ExtensionInput {
    /**
     * @param field declared string field
     * @return the literal value
     */
    String stringValue(String field);
    /**
     * @param field declared integer field
     * @return the signed integer
     */
    long longValue(String field);
    /**
     * @param field declared boolean field
     * @return the boolean value
     */
    boolean booleanValue(String field);
    /**
     * @param name declared exit
     * @return the destination step id
     */
    String exit(String name);
}
