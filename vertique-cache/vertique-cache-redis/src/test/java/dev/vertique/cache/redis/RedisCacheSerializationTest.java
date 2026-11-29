// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.cache.redis;

import static dev.vertique.cache.redis.RedisTestFixtures.KEY;
import static dev.vertique.cache.redis.RedisTestFixtures.REDIS_CONFIG;
import static dev.vertique.cache.redis.RedisTestFixtures.await;
import static dev.vertique.cache.redis.RedisTestFixtures.cacheConfig;
import static dev.vertique.cache.redis.RedisTestFixtures.get;
import static dev.vertique.cache.redis.RedisTestFixtures.profiles;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import dev.vertique.cache.CacheMode;
import dev.vertique.cache.config.CacheConfig;
import dev.vertique.cache.spi.CacheValueDescriptor;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.JsonProfileRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies selected JSON profile use, declared-type decoding, and codec fail-open behavior. */
class RedisCacheSerializationTest {

    @Test
    @DisplayName("uses the selected JSON profile and declared value type")
    void usesSelectedJsonProfileAndDeclaredType() throws Exception {
        ObjectMapper mapper = new ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        CacheConfig config = cacheConfig("snake");
        RedisTestFixtures.InMemoryRedisCommandClient commands = new RedisTestFixtures.InMemoryRedisCommandClient();
        RedisCacheStore store = RedisTestFixtures.store(commands, config, profiles("snake", mapper));
        Profile value = new Profile("Alice", 3);

        await(store.put(KEY, new CacheValueDescriptor(Profile.class, "snake"), value, java.time.Duration.ZERO));
        List<String> valueCommand = commands.setCommands.get(commands.setCommands.size() - 1);

        assertTrue(valueCommand.get(1).contains("\"display_name\""));
        assertFalse(valueCommand.get(1).contains("\"displayName\""));
        assertEquals(Optional.of(value), await(store.get(KEY, new CacheValueDescriptor(Profile.class, "snake"))));
    }

    @Test
    @DisplayName("reports a JSON codec failure to the shared fail-open runtime")
    void codecFailureIsReported() {
        RedisTestFixtures.InMemoryRedisCommandClient commands = new RedisTestFixtures.InMemoryRedisCommandClient();
        String generationKey = RedisCacheKey.generation(KEY.region(), REDIS_CONFIG, cacheConfig());
        String entryKey = RedisCacheKey.entry(KEY, "generation-1", REDIS_CONFIG, cacheConfig());
        commands.values.put(generationKey, "generation-1");
        commands.values.put(entryKey, "not-json");
        RedisCacheStore store =
                RedisTestFixtures.store(commands, cacheConfig(), profiles("system", new ObjectMapper()));

        assertThrows(Exception.class, () -> await(get(store, KEY, Profile.class)));
    }

    @Test
    @DisplayName("put writes the profile's encoded bytes and refuses a value over maxValueBytes")
    void putWritesTheEncodedBytesAndKeepsTheSizeBound() throws Exception {
        // Given a store on the system profile with a 40-byte value bound
        JsonProfileRegistry registry = profiles("system", new ObjectMapper());
        RedisTestFixtures.InMemoryRedisCommandClient commands = new RedisTestFixtures.InMemoryRedisCommandClient();
        RedisCacheStore store = RedisTestFixtures.store(commands, boundedConfig(40), registry);
        Profile small = new Profile("Al", 1);
        Profile large = new Profile("a-display-name-well-over-the-bound", 2);
        byte[] expected = registry.profile(JsonProfileId.of("system")).encodeToBytes(small);

        // When a small value and then an oversize value are put
        await(store.put(KEY, new CacheValueDescriptor(Profile.class, "system"), small, Duration.ZERO));
        RedisTestFixtures.ByteSet written = commands.byteSets.get(0);
        ExecutionException refused = assertThrows(
                ExecutionException.class,
                () -> await(store.put(KEY, new CacheValueDescriptor(Profile.class, "system"), large, Duration.ZERO)));

        // Then the stored bytes equal the profile's encoding, and the oversize value was refused and not stored
        assertArrayEquals(expected, written.value());
        assertEquals(1, commands.byteSets.size());
        assertTrue(refused.getCause().getMessage().contains("maxValueBytes"));
    }

    @Test
    @DisplayName(
            "put clamps a sub-millisecond TTL to 1, maps an overflowing TTL to Long.MAX_VALUE and sends no PX for zero")
    void putPassesTheFinalTtlToTheClient() throws Exception {
        RedisTestFixtures.InMemoryRedisCommandClient commands = new RedisTestFixtures.InMemoryRedisCommandClient();
        RedisCacheStore store =
                RedisTestFixtures.store(commands, cacheConfig(), profiles("system", new ObjectMapper()));
        CacheValueDescriptor descriptor = new CacheValueDescriptor(Profile.class, "system");
        Profile value = new Profile("Alice", 3);

        await(store.put(KEY, descriptor, value, Duration.ofNanos(1)));
        await(store.put(KEY, descriptor, value, Duration.ofSeconds(Long.MAX_VALUE)));
        await(store.put(KEY, descriptor, value, Duration.ofSeconds(5)));
        await(store.put(KEY, descriptor, value, Duration.ZERO));

        assertEquals(
                List.of(1L, Long.MAX_VALUE, 5_000L, 0L),
                commands.byteSets.stream()
                        .map(RedisTestFixtures.ByteSet::ttlMillis)
                        .toList());
        List<String> zeroTtlCommand = commands.setCommands.get(commands.setCommands.size() - 1);
        assertEquals(2, zeroTtlCommand.size());
    }

    @Test
    @DisplayName("put stores nothing for a negative TTL, a null value or a disabled cache")
    void putStoresNothingWhenNotApplicable() throws Exception {
        RedisTestFixtures.InMemoryRedisCommandClient commands = new RedisTestFixtures.InMemoryRedisCommandClient();
        JsonProfileRegistry registry = profiles("system", new ObjectMapper());
        RedisCacheStore store = RedisTestFixtures.store(commands, cacheConfig(), registry);
        CacheValueDescriptor descriptor = new CacheValueDescriptor(Profile.class, "system");
        CacheConfig disabled = new CacheConfig(
                false, CacheMode.CLUSTERED, 60, 86_400, "system", 1_024, 1_048_576, 10_000, 100, Map.of());
        RedisCacheStore disabledStore = RedisTestFixtures.store(commands, disabled, registry);

        await(store.put(KEY, descriptor, new Profile("A", 1), Duration.ofSeconds(-1)));
        await(store.put(KEY, descriptor, null, Duration.ZERO));
        await(disabledStore.put(KEY, descriptor, new Profile("A", 1), Duration.ZERO));

        assertTrue(commands.byteSets.isEmpty());
    }

    @Test
    @DisplayName("a failed write fails the returned future with the client's failure")
    void failedWriteFailsTheFuture() {
        RedisTestFixtures.InMemoryRedisCommandClient commands = new RedisTestFixtures.InMemoryRedisCommandClient();
        RedisCacheStore store =
                RedisTestFixtures.store(commands, cacheConfig(), profiles("system", new ObjectMapper()));
        IllegalStateException boom = new IllegalStateException("redis down");
        commands.failNextByteSet(boom);

        ExecutionException failure = assertThrows(
                ExecutionException.class,
                () -> await(store.put(
                        KEY, new CacheValueDescriptor(Profile.class, "system"), new Profile("A", 1), Duration.ZERO)));

        assertEquals(boom, failure.getCause());
    }

    @Test
    @DisplayName("the command seam accepts a byte-array value and a TTL in milliseconds")
    void commandSeamAcceptsBytes() throws Exception {
        RedisTestFixtures.InMemoryRedisCommandClient commands = new RedisTestFixtures.InMemoryRedisCommandClient();
        RedisCommandClient seam = commands;

        await(seam.set("key", new byte[] {'1'}, 7L));

        assertEquals(7L, commands.byteSets.get(0).ttlMillis());
    }

    private static CacheConfig boundedConfig(int maxValueBytes) {
        return new CacheConfig(
                true, CacheMode.CLUSTERED, 60, 86_400, "system", 1_024, maxValueBytes, 10_000, 100, Map.of());
    }

    record Profile(String displayName, int score) {}
}
