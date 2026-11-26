package com.andrews.archivedownloader.util;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.*;

class LimitedDownloadTest {
    @TempDir Path temp;

    @Test
    void cancelsBeforeForwardingAChunkThatExceedsTheLimit() {
        HttpResponse.BodySubscriber<byte[]> subscriber = LimitedDownload.bodyHandler(8).apply(null);
        TestSubscription subscription = new TestSubscription();
        subscriber.onSubscribe(subscription);
        subscriber.onNext(List.of(ByteBuffer.wrap(new byte[5])));
        subscriber.onNext(List.of(ByteBuffer.wrap(new byte[4])));
        assertTrue(subscription.cancelled);
        CompletionException failure = assertThrows(CompletionException.class,
                () -> subscriber.getBody().toCompletableFuture().join());
        assertInstanceOf(IOException.class, failure.getCause());
        // Late publisher callbacks cannot turn a rejected download into a successful one.
        subscriber.onNext(List.of(ByteBuffer.wrap(new byte[1])));
        subscriber.onComplete();
        assertTrue(subscriber.getBody().toCompletableFuture().isCompletedExceptionally());
    }

    @Test
    void acceptsBodyExactlyAtLimitAcrossMultipleBuffers() {
        HttpResponse.BodySubscriber<byte[]> subscriber = LimitedDownload.bodyHandler(3).apply(null);
        subscriber.onSubscribe(new TestSubscription());
        subscriber.onNext(List.of(ByteBuffer.wrap(new byte[]{1}), ByteBuffer.wrap(new byte[]{2, 3})));
        subscriber.onComplete();
        assertArrayEquals(new byte[]{1, 2, 3}, subscriber.getBody().toCompletableFuture().join());
    }

    @Test
    void limitsRealChunkedHttpResponseWithoutContentLength() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/archive", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                output.write(new byte[1024]);
            } catch (IOException ignored) {
                // The client intentionally cancels oversized bodies.
            }
        });
        server.start();
        try {
            URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/archive");
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder(uri).build();
            assertThrows(IOException.class, () -> client.send(request, LimitedDownload.bodyHandler(128)));
            assertEquals(1024, client.send(request, LimitedDownload.bodyHandler(1024)).body().length);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void limitsCachedFilesToo() throws Exception {
        Path path = temp.resolve("archive.zip");
        Files.write(path, new byte[]{1, 2, 3});
        assertThrows(IOException.class, () -> LimitedDownload.read(path, 2));
        assertArrayEquals(new byte[]{1, 2, 3}, LimitedDownload.read(path, 3));
    }

    private static final class TestSubscription implements Flow.Subscription {
        boolean cancelled;

        @Override
        public void request(long count) {}

        @Override
        public void cancel() {
            cancelled = true;
        }
    }
}
