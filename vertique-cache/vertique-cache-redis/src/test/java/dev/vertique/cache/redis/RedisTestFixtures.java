// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.cache.redis;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.cache.CacheMode;
import dev.vertique.cache.config.CacheConfig;
import dev.vertique.cache.spi.CacheRegion;
import dev.vertique.cache.spi.CacheValueDescriptor;
import dev.vertique.cache.spi.ResolvedCacheKey;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.JsonProfileRegistry;
import dev.vertique.json.Jackson2JsonProfileCodec;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.redis.client.Response;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class RedisTestFixtures {
    static final CacheRegion REGION = new CacheRegion("cache", "profiles", 2);
    static final ResolvedCacheKey KEY = new ResolvedCacheKey(REGION, "i2:N", "alice");
    static final CacheRedisConfig REDIS_CONFIG = new CacheRedisConfig("primary", "it", 1);

    private RedisTestFixtures() {}

    static CacheConfig cacheConfig() {
        return new CacheConfig(
                true, CacheMode.CLUSTERED, 60, 86_400, "system", 1_024, 1_048_576, 10_000, 100, Map.of());
    }

    static CacheConfig cacheConfig(String profile) {
        return new CacheConfig(
                true,
                CacheMode.CLUSTERED,
                60,
                86_400,
                profile,
                1_024,
                1_048_576,
                10_000,
                100,
                Map.of(
                        REGION.name(),
                        new dev.vertique.cache.config.CacheEntryConfig(CacheMode.CLUSTERED, -1, profile)));
    }

    static CacheValueDescriptor descriptor(Class<?> type) {
        return new CacheValueDescriptor(type, "system");
    }

    static Future<Optional<Object>> get(RedisCacheStore store, ResolvedCacheKey key, Class<?> type) {
        return store.get(key, descriptor(type));
    }

    static Future<Void> put(RedisCacheStore store, ResolvedCacheKey key, Object value, Class<?> type, Duration ttl) {
        return store.put(key, descriptor(type), value, ttl);
    }

    static RedisCacheStore store(RedisCommandClient commands, CacheConfig config, JsonProfileRegistry profiles) {
        return new RedisCacheStore(commands, REDIS_CONFIG, config, profiles);
    }

    static JsonProfileRegistry profiles(String id, ObjectMapper mapper) {
        JsonProfileId profileId = JsonProfileId.of(id);
        JsonProfileCodec profile = new Jackson2JsonProfileCodec() {
            @Override
            public JsonProfileId id() {
                return profileId;
            }

            @Override
            protected ObjectMapper mapper() {
                return mapper;
            }
        };
        return new JsonProfileRegistry() {
            @Override
            public JsonProfileCodec profile(JsonProfileId requested) {
                if (!profileId.equals(requested)) {
                    throw new IllegalArgumentException("unknown test JSON profile: " + requested);
                }
                return profile;
            }

            @Override
            public Set<JsonProfileId> profileIds() {
                return Set.of(profileId);
            }
        };
    }

    static Response response(String value) {
        if (value == null) {
            return null;
        }
        Response response = mock(Response.class);
        when(response.toString()).thenReturn(value);
        when(response.toBuffer()).thenReturn(Buffer.buffer(value, "UTF-8"));
        return response;
    }

    static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    record ByteSet(String key, byte[] value, long ttlMillis) {}

    static class InMemoryRedisCommandClient implements RedisCommandClient {
        final Map<String, String> values = new HashMap<>();
        final List<List<String>> setCommands = new ArrayList<>();
        final List<List<String>> delCommands = new ArrayList<>();
        /** Every byte-valued write the store sent through the byte-array seam, in order. */
        final List<ByteSet> byteSets = new ArrayList<>();

        private Future<Response> failNextSet;

        /** Makes the next byte-valued write fail with {@code failure}. */
        void failNextByteSet(Throwable failure) {
            failNextSet = Future.failedFuture(failure);
        }

        @Override
        public Future<Response> set(String key, byte[] value, long ttlMillis) {
            byteSets.add(new ByteSet(key, value.clone(), ttlMillis));
            if (failNextSet != null) {
                Future<Response> failed = failNextSet;
                failNextSet = null;
                return failed;
            }
            List<String> command = ttlMillis == 0
                    ? List.of(key, new String(value, StandardCharsets.UTF_8))
                    : List.of(key, new String(value, StandardCharsets.UTF_8), "PX", Long.toString(ttlMillis));
            return set(command);
        }

        @Override
        public Future<Response> get(String key) {
            return Future.succeededFuture(response(values.get(key)));
        }

        @Override
        public Future<Response> set(List<String> command) {
            setCommands.add(List.copyOf(command));
            String key = command.get(0);
            if (command.contains("NX") && values.containsKey(key)) {
                return Future.succeededFuture(null);
            }
            values.put(key, command.get(1));
            return Future.succeededFuture(response("OK"));
        }

        @Override
        public Future<Response> del(List<String> command) {
            delCommands.add(List.copyOf(command));
            command.forEach(values::remove);
            return Future.succeededFuture(response("1"));
        }
    }

    static final class ControllableRedisCommandClient extends InMemoryRedisCommandClient {
        private boolean blockEntryReads;
        private Promise<Response> blockedEntryRead;
        private CountDownLatch entryReadStarted;
        private Promise<Response> pendingDelete;

        void blockEntryReads() {
            blockEntryReads = true;
            entryReadStarted = new CountDownLatch(1);
        }

        boolean awaitEntryReadStarted() throws InterruptedException {
            return entryReadStarted.await(2, TimeUnit.SECONDS);
        }

        void releaseEntryRead() {
            blockEntryReads = false;
            blockedEntryRead.tryComplete(response(values.get(blockedEntryReadKey)));
        }

        private String blockedEntryReadKey;

        void blockNextDelete() {
            pendingDelete = Promise.promise();
        }

        void completeDelete() {
            pendingDelete.tryComplete(response("1"));
        }

        @Override
        public Future<Response> get(String key) {
            if (blockEntryReads && !key.endsWith(":generation")) {
                blockedEntryReadKey = key;
                blockedEntryRead = Promise.promise();
                entryReadStarted.countDown();
                return blockedEntryRead.future();
            }
            return super.get(key);
        }

        @Override
        public Future<Response> del(List<String> command) {
            delCommands.add(List.copyOf(command));
            if (pendingDelete != null) {
                command.forEach(values::remove);
                return pendingDelete.future();
            }
            return super.del(command);
        }
    }
}
