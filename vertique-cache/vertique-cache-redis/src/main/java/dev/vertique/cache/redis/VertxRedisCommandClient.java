// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.cache.redis;

import dev.vertique.redis.RedisClientRegistry;
import io.vertx.core.Future;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisAPI;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import java.util.List;

/** Package-private adapter from the Vert.x Redis API to the provider command boundary. */
final class VertxRedisCommandClient implements RedisCommandClient {
    private final Redis client;
    private final RedisAPI redis;

    private VertxRedisCommandClient(Redis client) {
        this.client = client;
        this.redis = RedisAPI.api(client);
    }

    static RedisCommandClient from(RedisClientRegistry clients, String connection) {
        return new VertxRedisCommandClient(clients.client(connection));
    }

    @Override
    public Future<Response> get(String key) {
        return redis.get(key);
    }

    @Override
    public Future<Response> set(List<String> command) {
        return redis.set(command);
    }

    @Override
    public Future<Response> set(String key, byte[] value, long ttlMillis) {
        Request request = Request.cmd(Command.SET).arg(key).arg(value);
        if (ttlMillis != 0) {
            request.arg("PX").arg(ttlMillis);
        }
        return client.send(request);
    }

    @Override
    public Future<Response> del(List<String> command) {
        return redis.del(command);
    }
}
