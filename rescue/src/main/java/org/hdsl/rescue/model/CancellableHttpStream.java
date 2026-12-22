/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.model;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/// Tracks one client's in-flight HTTP exchange so cancelling a turn can cancel
/// both the pending connect and a response stream blocked in `readLine`.
final class CancellableHttpStream {
    @FunctionalInterface
    interface BodyReader {
        void read(HttpResponse<InputStream> response, InputStream body)
                throws IOException, InterruptedException;
    }

    private final HttpClient client;
    private final AtomicLong generation = new AtomicLong();
    private final AtomicReference<CompletableFuture<HttpResponse<InputStream>>> pending = new AtomicReference<>();
    private final AtomicReference<InputStream> body = new AtomicReference<>();

    CancellableHttpStream(HttpClient client) {
        this.client = client;
    }

    void cancelCurrent() {
        generation.incrementAndGet();
        CompletableFuture<HttpResponse<InputStream>> future = pending.getAndSet(null);
        if (future != null) {
            future.cancel(true);
        }
        InputStream stream = body.getAndSet(null);
        if (stream != null) {
            closeQuietly(stream);
        }
    }

    void execute(HttpRequest request, BodyReader reader) throws IOException, InterruptedException {
        long gen = generation.get();
        if (isCancelled(gen)) {
            throw interrupted();
        }
        CompletableFuture<HttpResponse<InputStream>> future = client.sendAsync(
                request, HttpResponse.BodyHandlers.ofInputStream());
        pending.set(future);
        try {
            if (isCancelled(gen)) {
                throw interrupted();
            }
            HttpResponse<InputStream> response;
            try {
                response = future.get();
            } catch (ExecutionException e) {
                if (isCancelled(gen)) {
                    throw interrupted();
                }
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (cause instanceof IOException io) throw io;
                if (cause instanceof RuntimeException runtime) throw runtime;
                throw new IOException(cause.getMessage(), cause);
            } catch (CancellationException e) {
                throw interrupted();
            }

            InputStream stream = response.body();
            body.set(stream);
            try {
                if (isCancelled(gen)) {
                    throw interrupted();
                }
                reader.read(response, stream);
            } catch (IOException e) {
                if (isCancelled(gen)) throw interrupted();
                throw e;
            } catch (RuntimeException e) {
                if (isCancelled(gen)) throw interrupted();
                throw e;
            } finally {
                body.compareAndSet(stream, null);
                closeQuietly(stream);
            }
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            pending.compareAndSet(future, null);
        }
    }

    private boolean isCancelled(long gen) {
        return generation.get() != gen || Thread.currentThread().isInterrupted();
    }

    private static InterruptedException interrupted() {
        Thread.currentThread().interrupt();
        return new InterruptedException("model stream cancelled");
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }
}
