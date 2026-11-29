// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.cache.redis;

import io.vertx.core.Future;
import io.vertx.redis.client.Response;
import java.util.List;

/** Package-private asynchronous command boundary for the Redis cache provider. */
interface RedisCommandClient {
    /**
     * Reads one Redis key.
     *
     * @param key the Redis key
     * @return the asynchronous Redis response
     */
    Future<Response> get(String key);

    /**
     * Executes a Redis {@code SET} command represented as command arguments.
     *
     * @param command the command arguments, excluding the command name
     * @return the asynchronous Redis response
     */
    Future<Response> set(List<String> command);

    /**
     * Executes a Redis {@code SET} of a binary value, with a {@code PX} expiry unless {@code ttlMillis} is 0.
     *
     * @param key the Redis key
     * @param value the encoded value, written without an intermediate text copy
     * @param ttlMillis the expiry in milliseconds, or 0 for none
     * @return the asynchronous Redis response
     */
    Future<Response> set(String key, byte[] value, long ttlMillis);

    /**
     * Executes a Redis {@code DEL} command represented as command arguments.
     *
     * @param command the command arguments, excluding the command name
     * @return the asynchronous Redis response
     */
    Future<Response> del(List<String> command);
}
