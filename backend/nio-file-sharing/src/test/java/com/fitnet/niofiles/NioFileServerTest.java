package com.fitnet.niofiles;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class NioFileServerTest {
    @TempDir Path temp;
    private Path storage;
    private NioFileServer server;
    private NioFileClient client;

    @BeforeEach
    void start() throws IOException {
        storage = temp.resolve("storage");
        server = startServer(NioFileServer.DEFAULT_MAX_FILE_BYTES, Duration.ofSeconds(30));
        client = new NioFileClient("127.0.0.1", server.getPort(), Duration.ofSeconds(10));
    }

    @AfterEach
    void stop() {
        if (server != null) server.close();
    }

    private NioFileServer startServer(long maxBytes, Duration idle) throws IOException {
        NioFileServer started = new NioFileServer("127.0.0.1", 0, storage, maxBytes, idle);
        started.start();
        return started;
    }

    @Test
    void uploadsAndDownloadsEmptySmallAndLargeFiles() throws Exception {
        for (int size : new int[] {0, 11, 20 * 1024 * 1024 + 7}) {
            Path source = randomFile("file-" + size + ".bin", size);
            FileInfo uploaded = client.upload(source, source.getFileName().toString());
            assertEquals(size, uploaded.size());
            assertEquals(sha256(source), uploaded.sha256());

            Path target = temp.resolve("download-" + size + ".bin");
            FileInfo downloaded = client.download(uploaded.fileName(), target);
            assertEquals(uploaded, downloaded);
            assertEquals(-1, Files.mismatch(source, target), "downloaded bytes must match");
        }
        List<String> names = client.list().stream().map(FileInfo::fileName).toList();
        assertEquals(List.of("src-file-0.bin", "src-file-11.bin", "src-file-20971527.bin"), names);
        assertEquals(3, server.stats().snapshot().completedUploads());
        assertEquals(3, server.stats().snapshot().completedDownloads());
    }

    @Test
    void manyClientsTransferAtTheSameTime() throws Exception {
        int clients = 12;
        List<Path> sources = new ArrayList<>();
        for (int i = 0; i < clients; i++) sources.add(randomFile("parallel-" + i + ".bin", 2 * 1024 * 1024 + i));
        ExecutorService pool = Executors.newFixedThreadPool(clients);
        try {
            List<Future<FileInfo>> uploads = new ArrayList<>();
            for (Path source : sources) {
                uploads.add(pool.submit(() -> client.upload(source, source.getFileName().toString())));
            }
            for (Future<FileInfo> upload : uploads) upload.get(30, TimeUnit.SECONDS);

            List<Future<Path>> downloads = new ArrayList<>();
            for (Path source : sources) {
                downloads.add(pool.submit((Callable<Path>) () -> {
                    Path target = temp.resolve("copy-" + source.getFileName());
                    client.download(source.getFileName().toString(), target);
                    return target;
                }));
            }
            for (int i = 0; i < clients; i++) {
                Path target = downloads.get(i).get(30, TimeUnit.SECONDS);
                assertEquals(-1, Files.mismatch(sources.get(i), target));
            }
        } finally {
            pool.shutdownNow();
        }
        TransferStats.Snapshot stats = server.stats().snapshot();
        assertEquals(clients, stats.completedUploads());
        assertEquals(clients, stats.completedDownloads());
        assertEquals(0, stats.failedTransfers());
        assertEquals(1, selectorThreadCount(), "all clients are served by one selector thread");
    }

    @Test
    void stalledClientsDoNotBlockOtherTransfers() throws Exception {
        // Client A sends its header one byte at a time and then stops.
        SocketChannel byteByByte = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.getPort()));
        ByteBuffer header = FileProtocol.request(FileProtocol.OP_UPLOAD, "slow-header.bin", 10);
        byteByByte.write(ByteBuffer.wrap(new byte[] {header.get()}));
        byteByByte.write(ByteBuffer.wrap(new byte[] {header.get()}));

        // Client B sends a full header and 100 bytes of a 1 MB body, then stalls.
        byte[] slowBody = new byte[1024 * 1024];
        new Random(7).nextBytes(slowBody);
        SocketChannel stalled = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.getPort()));
        writeAll(stalled, FileProtocol.request(FileProtocol.OP_UPLOAD, "slow-body.bin", slowBody.length));
        writeAll(stalled, ByteBuffer.wrap(slowBody, 0, 100));
        waitUntil(() -> server.stats().snapshot().activeUploads() == 1);

        // Meanwhile a normal client completes a 5 MB round trip.
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            Path source = randomFile("fast.bin", 5 * 1024 * 1024);
            client.upload(source, "fast.bin");
            Path target = temp.resolve("fast-copy.bin");
            client.download("fast.bin", target);
            assertEquals(-1, Files.mismatch(source, target));
        });
        assertEquals(1, server.stats().snapshot().activeUploads(), "the stalled upload is still in progress");

        // The stalled client resumes and its upload finishes correctly.
        writeAll(stalled, ByteBuffer.wrap(slowBody, 100, slowBody.length - 100));
        ByteBuffer response = readResponse(stalled, 1 + 8 + 32);
        assertEquals(FileProtocol.STATUS_OK, response.get());
        assertEquals(slowBody.length, response.getLong());
        byte[] sha = new byte[32];
        response.get(sha);
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(slowBody)),
                HexFormat.of().formatHex(sha));
        stalled.close();

        // The byte-by-byte client is still connected and can finish too.
        while (header.hasRemaining()) byteByByte.write(ByteBuffer.wrap(new byte[] {header.get()}));
        writeAll(byteByByte, ByteBuffer.wrap("0123456789".getBytes(StandardCharsets.US_ASCII)));
        assertEquals(FileProtocol.STATUS_OK, readResponse(byteByByte, 41).get());
        byteByByte.close();
        assertEquals(1, selectorThreadCount());
    }

    @Test
    void rejectsPathTraversalAndUnknownFiles() throws Exception {
        for (String name : new String[] {"../secret.txt", "..\\secret.txt", "dir/file.txt", ".hidden", "C:evil"}) {
            try (SocketChannel raw = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.getPort()))) {
                writeAll(raw, FileProtocol.request(FileProtocol.OP_DOWNLOAD, name, 0));
                ByteBuffer response = readResponse(raw, 2);
                assertEquals(FileProtocol.STATUS_ERROR, response.get(), name);
                assertEquals(ErrorCode.BAD_REQUEST.wireValue(), response.get(), name);
            }
        }
        NioFileException missing = assertThrows(NioFileException.class,
                () -> client.download("missing.txt", temp.resolve("missing.txt")));
        assertEquals(ErrorCode.NOT_FOUND, missing.code());
        assertFalse(Files.exists(temp.resolve("missing.txt")));
        assertThrows(NioFileException.class, () -> client.upload(randomFile("ok.txt", 1), "../escape.txt"));
    }

    @Test
    void rejectsGarbageRequests() throws Exception {
        try (SocketChannel raw = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.getPort()))) {
            writeAll(raw, ByteBuffer.wrap("GET / HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII)));
            ByteBuffer response = readResponse(raw, 2);
            assertEquals(FileProtocol.STATUS_ERROR, response.get());
            assertEquals(ErrorCode.BAD_REQUEST.wireValue(), response.get());
        }
    }

    @Test
    void rejectsFilesOverTheSizeLimitWithoutLeavingPartialFiles() throws Exception {
        server.close();
        server = startServer(1024, Duration.ofSeconds(30));
        client = new NioFileClient("127.0.0.1", server.getPort());
        NioFileException tooLarge = assertThrows(NioFileException.class,
                () -> client.upload(randomFile("big.bin", 4 * 1024 * 1024), "big.bin"));
        assertEquals(ErrorCode.TOO_LARGE, tooLarge.code());
        assertTrue(client.list().isEmpty());
        assertEquals(List.of(), storageFiles());
    }

    @Test
    void abortedUploadIsCountedAsFailedAndCleanedUp() throws Exception {
        try (SocketChannel raw = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.getPort()))) {
            writeAll(raw, FileProtocol.request(FileProtocol.OP_UPLOAD, "aborted.bin", 1_000_000));
            writeAll(raw, ByteBuffer.wrap(new byte[5000]));
            waitUntil(() -> server.stats().snapshot().activeUploads() == 1);
        }
        waitUntil(() -> server.stats().snapshot().failedTransfers() == 1);
        assertEquals(0, server.stats().snapshot().activeUploads());
        assertEquals(List.of(), storageFiles());
        assertTrue(client.list().isEmpty());
    }

    @Test
    void idleConnectionsAreClosed() throws Exception {
        server.close();
        server = startServer(1024, Duration.ofMillis(300));
        try (SocketChannel raw = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.getPort()))) {
            raw.socket().setSoTimeout(5000);
            assertEquals(-1, raw.socket().getInputStream().read(), "server should close the idle connection");
        }
        waitUntil(() -> server.stats().snapshot().activeConnections() == 0);
    }

    @Test
    void indexesExistingFilesAndRemovesStalePartsOnStartup() throws Exception {
        server.close();
        Path existing = storage.resolve("notes.txt");
        Files.writeString(existing, "hello NIO");
        Files.writeString(storage.resolve(".stale.part"), "junk");
        server = startServer(1024, Duration.ofSeconds(30));
        client = new NioFileClient("127.0.0.1", server.getPort());
        assertEquals(List.of(new FileInfo("notes.txt", 9, sha256(existing))), client.list());
        assertFalse(Files.exists(storage.resolve(".stale.part")));
    }

    @Test
    void statsAreReportedOverTheProtocol() throws Exception {
        client.upload(randomFile("s.bin", 1000), "s.bin");
        TransferStats.Snapshot stats = client.stats();
        assertEquals(1, stats.completedUploads());
        assertEquals(1000, stats.bytesReceived());
        assertEquals(NioFileServer.THREAD_NAME, stats.selectorThread());
        assertEquals(1, stats.activeConnections(), "only the stats request itself is connected");
    }

    @Test
    void closeStopsTheServer() throws Exception {
        int port = server.getPort();
        server.close();
        assertEquals(0, selectorThreadCount());
        assertThrows(IOException.class, () -> new NioFileClient("127.0.0.1", port, Duration.ofSeconds(2)).list());
        server.close(); // idempotent
    }

    // ------------------------------------------------------------- helpers

    private Path randomFile(String name, int size) throws IOException {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        Path path = temp.resolve("src-" + name);
        Files.write(path, bytes);
        return path;
    }

    private static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    private List<String> storageFiles() throws IOException {
        try (Stream<Path> files = Files.list(storage)) {
            return files.map(p -> p.getFileName().toString()).toList();
        }
    }

    private static long selectorThreadCount() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals(NioFileServer.THREAD_NAME) && t.isAlive()).count();
    }

    private static void writeAll(SocketChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) channel.write(buffer);
    }

    private static ByteBuffer readResponse(SocketChannel channel, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) throw new IOException("closed after " + buffer.position() + " bytes");
        }
        return buffer.flip();
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("condition not reached within 5 s");
            Thread.sleep(20);
        }
    }
}
