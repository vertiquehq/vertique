// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.query;

import dev.vertique.db.exception.InvalidDataAccessUsageException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * INTERNAL — consumed only by the framework's query builders; not an application contract and free
 * to change without notice.
 *
 * <p>SQL scanning utility that is aware of parenthesis depth, single-quoted string literals, and
 * double-quoted identifiers. Used to detect SQL clauses at the top level of a query without
 * false-positive matches inside subqueries, CTEs, or window functions.
 *
 * <p>The scanner assigns each character a parenthesis nesting depth and only reports pattern
 * matches that occur at depth 0. Characters inside {@code '...'} (single-quoted string literals
 * with {@code ''} escape) and {@code "..."} (double-quoted identifiers with {@code ""} escape)
 * are assigned the depth of the opening quote character, so patterns inside those regions are
 * also suppressed.
 *
 * @see PgPagedQuery
 */
public final class SqlScanner {

    private SqlScanner() {}

    /** INTERNAL — non-trivia token. Protected text occupies a single opaque token. */
    public record Token(String text, int start, int depth) {
        @Override
        public String toString() {
            return "SqlScanner.Token";
        }
    }

    /** INTERNAL — preserve input offsets and terminate a final line comment before appending SQL. */
    public record Scan(String sql, List<Token> tokens) {
        @Override
        public String toString() {
            return "SqlScanner.Scan";
        }
    }

    private static final Pattern WORD = Pattern.compile("[a-zA-Z_\\x80-\\x{10ffff}][a-zA-Z_0-9$\\x80-\\x{10ffff}]*");
    private static final Pattern DOLLAR_QUOTE =
            Pattern.compile("\\$(?:[a-zA-Z_\\x80-\\x{10ffff}][a-zA-Z_0-9\\x80-\\x{10ffff}]*)?\\$");

    /** INTERNAL — tokenize executable SQL at every depth, preserving quoted regions and comments. */
    public static Scan scan(String sql) {
        var tokens = new ArrayList<Token>();
        Matcher word = WORD.matcher(sql);
        Matcher dollar = DOLLAR_QUOTE.matcher(sql);
        var delimiters = new ArrayDeque<Character>();
        int i = 0;
        while (i < sql.length()) {
            int start = i;
            char c = sql.charAt(i);
            if (" \t\n\r\f\u000b".indexOf(c) >= 0) {
                i++;
                continue;
            }
            if (sql.startsWith("--", i)) {
                i += 2;
                while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
                if (i == sql.length()) {
                    sql += "\n";
                    break;
                }
                continue;
            }
            if (sql.startsWith("/*", i)) {
                i = skipComment(sql, i + 2);
                continue;
            }
            boolean escaped = (c == 'e' || c == 'E') && sql.startsWith("'", i + 1);
            if (escaped || c == '\'' || c == '"') {
                i = skipQuoted(sql, escaped ? i + 1 : i, escaped);
                tokens.add(new Token("", start, delimiters.size()));
                continue;
            }
            if (c == '$' && dollar.region(i, sql.length()).lookingAt()) {
                int end = sql.indexOf(dollar.group(), dollar.end());
                if (end < 0) {
                    throw malformed();
                }
                i = end + dollar.group().length();
                tokens.add(new Token("", start, delimiters.size()));
                continue;
            }
            if (word.region(i, sql.length()).lookingAt()) {
                i = word.end();
            } else {
                i++;
                // Keep a decimal point attached to a number, distinct from name qualification.
                if (c >= '0' && c <= '9' && sql.startsWith(".", i)) {
                    i++;
                }
                if (c == '$') {
                    while (i < sql.length() && sql.charAt(i) >= '0' && sql.charAt(i) <= '9') {
                        i++;
                    }
                }
            }
            if (c == ')' || c == ']') {
                if (delimiters.isEmpty() || delimiters.pop() != c) {
                    throw malformed();
                }
            }
            tokens.add(new Token(sql.substring(start, i), start, delimiters.size()));
            if (c == '(' || c == '[') {
                delimiters.push(c == '(' ? ')' : ']');
            }
        }
        if (!delimiters.isEmpty()) {
            throw malformed();
        }
        return new Scan(sql, List.copyOf(tokens));
    }

    private static int skipComment(String sql, int index) {
        int depth = 1;
        while (index < sql.length()) {
            if (sql.startsWith("/*", index)) {
                depth++;
                index += 2;
            } else if (sql.startsWith("*/", index)) {
                index += 2;
                if (--depth == 0) {
                    return index;
                }
            } else {
                index++;
            }
        }
        throw malformed();
    }

    private static int skipQuoted(String sql, int index, boolean escaped) {
        char quote = sql.charAt(index++);
        while (index < sql.length()) {
            char next = sql.charAt(index++);
            if (escaped && next == '\\') {
                index++;
            } else if (next == quote) {
                if (index == sql.length() || sql.charAt(index) != quote) {
                    return index;
                }
                index++;
            }
        }
        throw malformed();
    }

    private static InvalidDataAccessUsageException malformed() {
        return new InvalidDataAccessUsageException("Unbalanced SQL expression");
    }

    /**
     * Returns {@code true} if the given SQL contains a match for the pattern at top-level
     * (parenthesis depth 0), ignoring matches inside parenthesized subqueries, single-quoted
     * string literals, and double-quoted identifiers.
     *
     * @param sql     the SQL string to scan
     * @param pattern the pattern to search for at top level
     * @return {@code true} if the pattern matches at least one position at depth 0
     * @throws NullPointerException if {@code sql} or {@code pattern} is null
     */
    public static boolean containsAtTopLevel(String sql, Pattern pattern) {
        Objects.requireNonNull(sql, "sql");
        Objects.requireNonNull(pattern, "pattern");
        boolean[] suppressed = computeSuppressed(sql);
        Matcher matcher = pattern.matcher(sql);
        while (matcher.find()) {
            if (!suppressed[matcher.start()]) {
                return true;
            }
        }
        return false;
    }

    /**
     * Computes a suppression array where {@code suppressed[i]} is {@code true} if character
     * position {@code i} is inside a parenthesized subquery (depth &gt; 0), a single-quoted string
     * literal, or a double-quoted identifier.
     *
     * <p>Positions at the top level (parenthesis depth 0) outside of any quoted context have
     * {@code suppressed[i] == false}.
     *
     * @param sql the SQL string to analyze
     * @return a boolean array of length {@code sql.length()}
     */
    private static boolean[] computeSuppressed(String sql) {
        int len = sql.length();
        boolean[] suppressed = new boolean[len];
        int currentDepth = 0;
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (c == '\'') {
                // Single-quoted string literal: all characters inside are suppressed
                suppressed[i] = currentDepth > 0;
                i++;
                while (i < len) {
                    suppressed[i] = true; // content inside the literal is always suppressed
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            // Escaped quote ''
                            i++;
                            suppressed[i] = true;
                        } else {
                            // End of string literal
                            break;
                        }
                    }
                    i++;
                }
            } else if (c == '"') {
                // Double-quoted identifier: all characters inside are suppressed
                suppressed[i] = currentDepth > 0;
                i++;
                while (i < len) {
                    suppressed[i] = true; // content inside the identifier is always suppressed
                    if (sql.charAt(i) == '"') {
                        if (i + 1 < len && sql.charAt(i + 1) == '"') {
                            // Escaped quote ""
                            i++;
                            suppressed[i] = true;
                        } else {
                            // End of quoted identifier
                            break;
                        }
                    }
                    i++;
                }
            } else if (c == '(') {
                suppressed[i] = currentDepth > 0;
                currentDepth++;
            } else if (c == ')') {
                currentDepth = Math.max(0, currentDepth - 1);
                suppressed[i] = currentDepth > 0;
            } else {
                suppressed[i] = currentDepth > 0;
            }
            i++;
        }
        return suppressed;
    }
}
