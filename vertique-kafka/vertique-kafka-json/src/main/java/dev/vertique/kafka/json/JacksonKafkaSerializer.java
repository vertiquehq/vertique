// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.kafka.json;

import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.kafka.KafkaRecordHeaders;
import dev.vertique.kafka.SerializationException;
import dev.vertique.kafka.serialization.KafkaSerializer;
import jakarta.annotation.Nullable;

/**
 * Default Jackson JSON serializer for Kafka producer messages.
 *
 * <p>The no-arg constructor does not capture a profile: it resolves {@link VertiqueJson#codec()} — the
 * process JSON codec — lazily, on every {@link #serialize} call. A no-arg serde may be built before
 * the process codec is installed (e.g. at Dagger graph construction time), so capturing it eagerly
 * at construction would freeze in the pre-install codec; resolving per call always observes the
 * currently-installed one. The profile constructor accepts a caller-supplied {@link JsonProfileCodec}
 * and stays eager — the caller controls its lifecycle.
 *
 * @param <V> the value type
 */
public class JacksonKafkaSerializer<V> implements KafkaSerializer<V> {

    @Nullable
    private final JsonProfileCodec profile;

    /**
     * Creates a serializer that resolves the process JSON codec ({@link VertiqueJson#codec()})
     * lazily, on every {@link #serialize} call, rather than capturing it at construction time.
     */
    public JacksonKafkaSerializer() {
        this.profile = null;
    }

    /**
     * Creates a serializer that encodes with the given profile, captured eagerly at construction.
     *
     * @param profile the JSON profile to encode with
     */
    public JacksonKafkaSerializer(JsonProfileCodec profile) {
        this.profile = profile;
    }

    /**
     * Serializes the value as JSON. The headers are not used.
     *
     * @param value the value to serialize
     * @param topic the target Kafka topic; used only in the failure message
     * @param headers the application headers of the record being sent; ignored
     * @return the JSON bytes
     * @throws SerializationException if the value cannot be serialized
     */
    @Override
    public byte[] serialize(V value, String topic, KafkaRecordHeaders headers) {
        JsonProfileCodec resolved = profile != null ? profile : VertiqueJson.codec();
        try {
            return resolved.encodeToBytes(value);
        } catch (Exception e) {
            // Message is intentionally value-free: codec exception messages can embed field values
            // of the record being sent, which must not leak into operator logs. The Jackson exception
            // is preserved as the cause for stacktrace debugging.
            throw new SerializationException(
                    "Failed to serialize "
                            + (value == null ? "null" : value.getClass().getSimpleName()) + " for topic " + topic,
                    e);
        }
    }
}
