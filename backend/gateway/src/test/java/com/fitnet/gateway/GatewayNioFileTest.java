package com.fitnet.gateway;

import com.fitnet.niofiles.NioFileClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class GatewayNioFileTest {
    private static final String ORIGIN = "http://localhost:3000";
    private static GatewayServer gateway;
    private static HttpClient http;
    private static String base;

    @BeforeAll
    static void start() throws Exception {
        gateway = new GatewayServer(0, ORIGIN, null);
        gateway.start();
        http = HttpClient.newHttpClient();
        base = "http://127.0.0.1:" + gateway.getPort() + "/api/nio-files";
    }

    @AfterAll
    static void stop() {
        if (gateway != null) gateway.close();
    }

    @Test
    void uploadsListsDownloadsAndReportsStatsThroughTheNioServer() throws Exception {
        byte[] content = new byte[3 * 1024 * 1024 + 5];
        new Random(5).nextBytes(content);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));

        HttpResponse<String> upload = http.send(HttpRequest.newBuilder(URI.create(base))
                .header("X-Filename", "lecture notes.pdf")
                .header("Origin", ORIGIN)
                .POST(HttpRequest.BodyPublishers.ofByteArray(content)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, upload.statusCode(), upload.body());
        assertTrue(upload.body().contains("\"sha256\":\"" + sha + "\""));
        assertEquals(ORIGIN, upload.headers().firstValue("Access-Control-Allow-Origin").orElse(null));

        HttpResponse<String> list = http.send(HttpRequest.newBuilder(URI.create(base)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, list.statusCode());
        assertEquals("[{\"fileName\":\"lecture notes.pdf\",\"size\":" + content.length + ",\"sha256\":\"" + sha + "\"}]",
                list.body());

        HttpResponse<byte[]> download = http.send(HttpRequest.newBuilder(
                URI.create(base + "/download/lecture%20notes.pdf")).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, download.statusCode());
        assertArrayEquals(content, download.body());
        assertEquals(sha, download.headers().firstValue("X-File-SHA256").orElse(null));

        HttpResponse<String> stats = http.send(HttpRequest.newBuilder(URI.create(base + "/stats")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, stats.statusCode());
        assertTrue(stats.body().contains("\"completedUploads\":1"), stats.body());
        assertTrue(stats.body().contains("\"completedDownloads\":1"), stats.body());
        assertTrue(stats.body().contains("\"selectorThread\":\"fitnet-nio-file-selector\""), stats.body());

        // The NIO server is reachable directly over TCP too, not only through HTTP.
        assertEquals(1, new NioFileClient("127.0.0.1", gateway.getNioFilePort()).list().size());
    }

    @Test
    void mapsErrorsToHttpStatuses() throws Exception {
        HttpResponse<String> missing = http.send(HttpRequest.newBuilder(
                URI.create(base + "/download/missing.txt")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(404, missing.statusCode());
        assertEquals("{\"error\":\"File not found\"}", missing.body());

        HttpResponse<String> traversal = http.send(HttpRequest.newBuilder(
                URI.create(base + "/download/..%2Fsecret")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, traversal.statusCode());

        HttpResponse<String> noName = http.send(HttpRequest.newBuilder(URI.create(base))
                .POST(HttpRequest.BodyPublishers.ofString("x")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, noName.statusCode());

        HttpResponse<String> unknown = http.send(HttpRequest.newBuilder(URI.create(base + "/nope")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, unknown.statusCode());
    }
}
