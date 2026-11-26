package com.andrews.archivedownloader.util;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** Bounds attachment bodies using actual received bytes, even without a Content-Length header. */
final class LimitedDownload {
    static final int MAX_BYTES = 512 * 1024 * 1024;

    private LimitedDownload() {}

    static HttpResponse.BodyHandler<byte[]> bodyHandler(int limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("Download limit must not be negative");
        }
        return response -> new Subscriber(limit);
    }

    static byte[] read(Path path, int limit) throws IOException {
        if (limit < 0 || limit == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid download limit");
        }
        if (Files.size(path) > limit) {
            throw new IOException("Download exceeds allowed size");
        }
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new IOException("Download exceeds allowed size");
            }
            return bytes;
        }
    }

    private static final class Subscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private final long limit;
        private Flow.Subscription subscription;
        private long received;
        private boolean done;

        Subscriber(long limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (done) {
                return;
            }
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > limit - received) {
                    done = true;
                    subscription.cancel();
                    delegate.onError(new IOException("Download exceeds allowed size"));
                    return;
                }
                received += buffer.remaining();
            }
            delegate.onNext(buffers);
        }

        @Override
        public void onError(Throwable failure) {
            if (!done) {
                done = true;
                delegate.onError(failure);
            }
        }

        @Override
        public void onComplete() {
            if (!done) {
                done = true;
                delegate.onComplete();
            }
        }
    }
}
