// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.auth.jwt;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** Caps the actual response bytes, including chunked responses without a Content-Length. */
final class JwksBodySubscriber implements HttpResponse.BodySubscriber<String> {
    private final HttpResponse.BodySubscriber<String> body =
            HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
    private Flow.Subscription subscription;
    private int remaining = 1024 * 1024;

    @Override
    public CompletionStage<String> getBody() {
        return body.getBody();
    }

    @Override
    public void onSubscribe(Flow.Subscription value) {
        subscription = value;
        body.onSubscribe(value);
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
        if (remaining < 0) return;
        for (ByteBuffer buffer : buffers) {
            remaining -= buffer.remaining();
            if (remaining < 0) {
                subscription.cancel();
                body.onError(new IOException("JWKS exceeds 1 MiB"));
                return;
            }
        }
        body.onNext(buffers);
    }

    @Override
    public void onError(Throwable error) {
        if (remaining >= 0) body.onError(error);
    }

    @Override
    public void onComplete() {
        if (remaining >= 0) body.onComplete();
    }
}
