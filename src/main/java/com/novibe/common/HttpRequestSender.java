package com.novibe.common;

import com.google.gson.Gson;
import com.novibe.common.base_structures.DnsProfile;
import com.novibe.common.exception.DnsHttpError;
import com.novibe.common.util.Jsonable;
import com.novibe.common.util.Log;
import lombok.Setter;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.Objects.isNull;

@Setter(onMethod_ = @Autowired)
public abstract class HttpRequestSender {

    private static final int[] DEFAULT_429_BACKOFF_SECONDS = {15, 30, 45, 60, 60};

    private final Semaphore semaphore = new Semaphore(maxConcurrentRequests());
    private final Object writePaceLock = new Object();
    private final AtomicLong nextWriteAllowedAtMillis = new AtomicLong(0);

    protected static final String GET = "GET";
    protected static final String POST = "POST";
    protected static final String DELETE = "DELETE";

    protected abstract String apiUrl();

    protected abstract String authHeaderName();

    protected abstract String authHeaderValue();

    protected abstract void react401();

    protected abstract void react403();

    protected abstract void react404(DnsHttpError dnsHttpError);

    protected int maxConcurrentRequests() {
        return 100;
    }

    protected long writeDelayMillis() {
        return 0;
    }

    protected int max429Retries() {
        return 0;
    }

    protected HttpClient httpClient;
    protected Gson jsonMapper;
    protected DnsProfile dnsProfile;

    public <T> T get(String path, Class<T> responseType) {
        return sendRequest(GET, path, null, responseType);
    }

    public <T, R extends Jsonable> T post(String path, R requestBody, Class<T> responseType) {
        return sendRequest(POST, path, requestBody, responseType);
    }

    public <T> T delete(String path, Class<T> responseType) {
        return sendRequest(DELETE, path, null, responseType);

    }

    protected <T, R extends Jsonable> T sendRequest(String method, String path, R body, Class<T> responseBody) {
        URI uri = URI.create(apiUrl() + (isNull(path) ? "" : path));
        HttpRequest.BodyPublisher requestBody;
        if (isNull(body)) {
            requestBody = HttpRequest.BodyPublishers.noBody();
        } else {
            requestBody = HttpRequest.BodyPublishers.ofString(body.toJson());
        }
        HttpRequest request = HttpRequest.newBuilder(uri)
                .header(authHeaderName(), authHeaderValue())
                .header("Content-Type", "application/json")
                .method(method, requestBody)
                .build();
        try {
            semaphore.acquire();
            try {
                HttpResponse<String> response = sendWithRetry(method, uri, request);
                if (response.statusCode() > 299) {
                    DnsHttpError httpError = new DnsHttpError(response, body);
                    switch (response.statusCode()) {
                        case 401 -> react401();
                        case 403 -> react403();
                        case 404 -> react404(httpError);
                        default -> throw httpError;
                    }
                }
                if (response.body().isEmpty()) {
                    return null;
                }
                return jsonMapper.fromJson(response.body(), responseBody);
            } finally {
                semaphore.release();
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new RuntimeException(e);
        }
    }

    private HttpResponse<String> sendWithRetry(String method, URI uri, HttpRequest request)
            throws IOException, InterruptedException {
        for (int attempt = 0; ; attempt++) {
            waitForWriteSlotIfNeeded(method);
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 429 && attempt < max429Retries()) {
                long waitSeconds = resolveRetryAfterSeconds(response, attempt);
                Log.io("Rate limit hit (429) on %s %s. Waiting %d s before retry (%d/%d)..."
                        .formatted(method, uri, waitSeconds, attempt + 1, max429Retries()));
                Thread.sleep(Duration.ofSeconds(waitSeconds));
                continue;
            }
            return response;
        }
    }

    private void waitForWriteSlotIfNeeded(String method) throws InterruptedException {
        long delayMillis = writeDelayMillis();
        if (delayMillis <= 0 || !isWriteMethod(method)) {
            return;
        }
        synchronized (writePaceLock) {
            long now = System.currentTimeMillis();
            long allowedAt = nextWriteAllowedAtMillis.get();
            if (allowedAt > now) {
                Thread.sleep(allowedAt - now);
            }
            nextWriteAllowedAtMillis.set(System.currentTimeMillis() + delayMillis);
        }
    }

    private boolean isWriteMethod(String method) {
        return POST.equals(method) || DELETE.equals(method);
    }

    private long resolveRetryAfterSeconds(HttpResponse<String> response, int attempt) {
        long fallback = DEFAULT_429_BACKOFF_SECONDS[Math.min(attempt, DEFAULT_429_BACKOFF_SECONDS.length - 1)];
        return response.headers().firstValue("Retry-After")
                .map(String::strip)
                .map(value -> {
                    try {
                        long parsed = Long.parseLong(value);
                        return Math.clamp(parsed, 1L, 120L);
                    } catch (NumberFormatException ignored) {
                        return fallback;
                    }
                })
                .orElse(fallback);
    }
}
