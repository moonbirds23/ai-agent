package com.zzp.aiagent.health;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Bounded, cached, non-billable readiness check for the required core service. */
public class CoreServiceHealthIndicator implements HealthIndicator {
    private final URI healthUri;
    private final Duration timeout;
    private final HttpClient httpClient;
    private final PassiveDependencyHealthRegistry registry;
    private final PassiveDependencyHealthIndicator delegate;

    public CoreServiceHealthIndicator(URI baseUri, Duration timeout,
                                      PassiveDependencyHealthRegistry registry) {
        this(baseUri, timeout, registry, HttpClient.newBuilder().connectTimeout(timeout).build());
    }

    CoreServiceHealthIndicator(URI baseUri, Duration timeout,
                               PassiveDependencyHealthRegistry registry, HttpClient httpClient) {
        if (timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("timeout must be positive");
        this.healthUri = baseUri.resolve("/api/v1/health");
        this.timeout = timeout;
        this.registry = registry;
        this.httpClient = httpClient;
        this.delegate = new PassiveDependencyHealthIndicator(HealthConfiguration.CORE, true, registry);
    }

    @Override
    public synchronized Health health() {
        ComponentHealth cached = registry.snapshot(HealthConfiguration.CORE);
        if (cached.status() != ComponentStatus.UNKNOWN) return delegate.health();
        try {
            HttpRequest request = HttpRequest.newBuilder(healthUri).timeout(timeout).GET().build();
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                registry.success(HealthConfiguration.CORE);
            } else {
                registry.failure(HealthConfiguration.CORE, HealthErrorCategory.UPSTREAM);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            registry.failure(HealthConfiguration.CORE, HealthErrorCategory.CONNECTION);
        } catch (Exception failure) {
            registry.failure(HealthConfiguration.CORE, ExternalDependencyObservationAspect.classify(failure));
        }
        return delegate.health();
    }
}
