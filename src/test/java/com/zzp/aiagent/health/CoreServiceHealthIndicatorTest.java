package com.zzp.aiagent.health;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class CoreServiceHealthIndicatorTest {
    @Test
    void boundedProbeIsCachedAndDoesNotExposeUriOrResponse() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/health", exchange -> {
            calls.incrementAndGet();
            byte[] body = "provider-secret-response".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var registry = new PassiveDependencyHealthRegistry(List.of("CORE"),
                    Duration.ofMinutes(1), Clock.systemUTC());
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var indicator = new CoreServiceHealthIndicator(base, Duration.ofSeconds(2), registry);

            assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
            assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
            assertThat(calls).hasValue(1);
            assertThat(indicator.health().getDetails()).containsOnlyKeys("component", "status", "checkedAt",
                    "lastSuccessAt", "errorCategory", "cacheAge");
            assertThat(indicator.health().getDetails().toString()).doesNotContain("127.0.0.1", "secret");
        } finally {
            server.stop(0);
        }
    }
}
