package com.fitnet.gateway;

import com.fitnet.presence.HeartbeatClient;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class GatewayPresenceTest {
    private static final String ORIGIN = "http://localhost:3000";
    private static final Pattern USER = Pattern.compile(
            "\\[\\{\"userId\":\"student01\",\"status\":\"(ONLINE|OFFLINE)\",\"lastSeen\":\"([^\"]+Z)\"\\}\\]");

    @Test
    void exposesLiveUdpPresenceAndPreservesLastSeenOnExpiry() throws Exception {
        try (GatewayServer gateway = new GatewayServer(0, ORIGIN, null,
                0, Duration.ofSeconds(2), Duration.ofMillis(25));
             HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            gateway.start();
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + gateway.getPort() + "/api/presence/users"))
                    .header("Origin", ORIGIN)
                    .timeout(Duration.ofSeconds(2))
                    .build();

            HttpResponse<String> initial = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, initial.statusCode());
            assertEquals("[]", initial.body());
            assertEquals("application/json; charset=utf-8", initial.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("no-store", initial.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(ORIGIN, initial.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());

            try (HeartbeatClient client = new HeartbeatClient("127.0.0.1", gateway.getPresencePort(), "student01")) {
                client.sendHeartbeat();
                Instant firstSeen = awaitStatus(http, request, "ONLINE");
                assertEquals(firstSeen, awaitStatus(http, request, "OFFLINE"));
                client.sendHeartbeat();
                assertTrue(awaitStatus(http, request, "ONLINE").isAfter(firstSeen));
            }
        }
    }

    private Instant awaitStatus(HttpClient http, HttpRequest request, String status) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        String lastBody;
        do {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            lastBody = response.body();
            if (!"[]".equals(lastBody)) {
                var user = USER.matcher(lastBody);
                assertTrue(user.matches(), "Unexpected presence response: " + lastBody);
                if (status.equals(user.group(1))) return Instant.parse(user.group(2));
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        return fail("Timed out waiting for " + status + ". Last response: " + lastBody);
    }
}
