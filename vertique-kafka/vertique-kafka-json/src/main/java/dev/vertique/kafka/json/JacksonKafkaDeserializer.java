// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.kafka.json;

import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.kafka.DeserializationException;
import dev.vertique.kafka.KafkaRecordHeaders;
import dev.vertique.kafka.serialization.KafkaDeserializer;
import jakarta.annotation.Nullable;

/**
 * Default Jackson JSON deserializer for Kafka record values.
 *
 * <p>The no-arg constructor does not capture a profile: it resolves {@link VertiqueJson#codec()} — the
 * process JSON codec — lazily, on every {@link #deserialize} call. A no-arg serde may be built
 * before the process codec is installed (e.g. at Dagger graph construction time), so capturing it
 * eagerly at construction would freeze in the pre-install codec; resolving per call always observes
 * the currently-installed one. The profile constructor accepts a caller-supplied
 * {@link JsonProfileCodec} and stays eager — the caller controls its lifecycle.
 *
 * <p>An {@code Object} value type receives the profile's {@code JsonObject} or {@code JsonArray}.
 *
 * @param <V> the value type
 */
public class JacksonKafkaDeserializer<V> implements KafkaDeserializer<V> {

    @Nullable
    private final JsonProfileCodec profile;

    private final Class<V> type;

    /**
     * Creates a deserializer that resolves the process JSON codec ({@link VertiqueJson#codec()})
     * lazily, on every {@link #deserialize} call, rather than capturing it at construction time.
     *
     * @param type the target type
     */
    public JacksonKafkaDeserializer(Class<V> type) {
        this.type = type;
        this.profile = null;
    }

    /**
     * Creates a deserializer that decodes with the given profile, captured eagerly at construction.
     *
     * @param type the target type
     * @param profile the JSON profile to decode with
     */
    public JacksonKafkaDeserializer(Class<V> type, JsonProfileCodec profile) {
        this.type = type;
        this.profile = profile;
    }

    /**
     * Deserializes the bytes as JSON into the target type. The topic and the headers are not used.
     *
     * @param data the raw message bytes
     * @param topic the source topic; used only in the failure message
     * @param headers the record headers as received; ignored
     * @return the deserialized value
     * @throws DeserializationException if the bytes are not valid JSON for the target type
     */
    @Override
    public V deserialize(byte[] data, String topic, KafkaRecordHeaders headers) throws DeserializationException {
        JsonProfileCodec resolved = profile != null ? profile : VertiqueJson.codec();
        try {
            return resolved.decode(data, type);
        } catch (Exception e) {
            // Message is intentionally value-free: codec exception messages can embed offending
            // scalar values from the untrusted record, which must not leak into operator logs or
            // DLQ headers. The codec exception is preserved as the cause for stacktrace debugging.
            throw new DeserializationException(
                    "Failed to deserialize " + type.getSimpleName() + " from topic " + topic, e);
        }
    }
}
