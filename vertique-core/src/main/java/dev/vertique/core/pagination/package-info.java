// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

/**
 * Backend-neutral pagination. {@link dev.vertique.core.pagination.OffsetRequest} selects a numbered page
 * whose {@link dev.vertique.core.pagination.OffsetResult} includes the total. For cursor pagination,
 * {@link dev.vertique.core.pagination.PageRequest} asks for a page and
 * {@link dev.vertique.core.pagination.Page} carries one. Cursor tokens are raw strings owned by the backend
 * that produced them.
 */
package dev.vertique.core.pagination;
