package com.sharedworld.core;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sends one request and gives up when it stops making progress.
 *
 * <p>{@link HttpRequest#timeout} can't do this. It stops counting when the
 * response headers arrive, so a download that stalls afterwards waits forever,
 * and it limits the whole upload, however steadily that is going.
 */
final class StallGuard {

    private final Duration stall;
    private final Duration answer;
    private volatile long lastProgress = System.nanoTime();
    /** True from the end of the request body until the response starts. */
    private volatile boolean serverWorking;

    /**
     * @param stall  longest time without any data moving
     * @param answer longest time the server may take to start answering once
     *               it has the whole request
     */
    private StallGuard(Duration stall, Duration answer) {
        this.stall = stall;
        this.answer = answer;
    }

    /** {@code handler} must read the whole body before the response counts as
     *  complete, so not {@code BodyHandlers.ofInputStream()}. */
    static <T> HttpResponse<T> send(HttpClient http, HttpRequest request,
                                    HttpResponse.BodyHandler<T> handler,
                                    Duration stall, Duration answer)
            throws IOException, InterruptedException {
        return new StallGuard(stall, answer).send(http, request, handler);
    }

    private <T> HttpResponse<T> send(HttpClient http, HttpRequest request,
                                     HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        HttpRequest watched = request;
        if (request.bodyPublisher().isPresent()) {
            watched = HttpRequest.newBuilder(request, (name, value) -> true)
                    .method(request.method(), new Sending(request.bodyPublisher().get()))
                    .build();
        } else {
            serverWorking = true;
        }
        CompletableFuture<HttpResponse<T>> response = http.sendAsync(watched, info -> {
            serverWorking = false;
            progress();
            return new Receiving<>(handler.apply(info));
        });
        try {
            while (true) {
                long limit = (serverWorking ? answer : stall).toNanos();
                long left = limit - (System.nanoTime() - lastProgress);
                if (left <= 0) {
                    throw new HttpTimeoutException("no data for "
                            + TimeUnit.NANOSECONDS.toSeconds(limit) + " seconds");
                }
                try {
                    // Look again at least every second: the limit changes
                    // when the request body has been sent.
                    return response.get(Math.min(left, 1_000_000_000L), TimeUnit.NANOSECONDS);
                } catch (TimeoutException stillGoing) {
                    // Check the progress.
                }
            }
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException(cause);
        } finally {
            // Closes the connection if we are leaving early.
            response.cancel(true);
        }
    }

    private void progress() {
        lastProgress = System.nanoTime();
    }

    private final class Sending implements HttpRequest.BodyPublisher {
        private final HttpRequest.BodyPublisher body;

        Sending(HttpRequest.BodyPublisher body) {
            this.body = body;
        }

        @Override public long contentLength() {
            return body.contentLength();
        }

        @Override public void subscribe(Flow.Subscriber<? super ByteBuffer> to) {
            body.subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription s) { to.onSubscribe(s); }
                @Override public void onNext(ByteBuffer b) { progress(); to.onNext(b); }
                @Override public void onError(Throwable t) { to.onError(t); }
                @Override public void onComplete() {
                    progress();
                    serverWorking = true;
                    to.onComplete();
                }
            });
        }
    }

    private final class Receiving<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> to;

        Receiving(HttpResponse.BodySubscriber<T> to) {
            this.to = to;
        }

        @Override public CompletionStage<T> getBody() { return to.getBody(); }
        @Override public void onSubscribe(Flow.Subscription s) { to.onSubscribe(s); }
        @Override public void onNext(List<ByteBuffer> b) { progress(); to.onNext(b); }
        @Override public void onError(Throwable t) { to.onError(t); }
        @Override public void onComplete() { to.onComplete(); }
    }
}
