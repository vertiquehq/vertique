// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.reflect.foreign;

/**
 * A public generic class with a package-private method, extended through a class of another
 * package.
 *
 * @param <T> the parameter type
 */
public class RelayBase<T> {

    void m(T value) {}
}
