package com.fitnet.niofiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Two-minute demonstration: many clients upload and then download files at the
 * same time, and the server handles all of them on one selector thread.
 *
 * <pre>
 * java -cp nio-file-sharing/target/classes com.fitnet.niofiles.NioFileSharingDemo [clients] [sizeMB] [host:port]
 * </pre>
 *
 * Without {@code host:port} the demo starts its own server; with it, the demo
 * drives an already running server (for example the one inside the Gateway, so
 * the browser's live stats show the burst).
 */
public final class NioFileSharingDemo {
    private NioFileSharingDemo() { }

    public static void main(String[] args) throws Exception {
        int clients = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        int sizeMb = args.length > 1 ? Integer.parseInt(args[1]) : 16;
        NioFileServer ownServer = null;
        String host = "127.0.0.1";
        int port;
        Path work = Files.createTempDirectory("fitnet-nio-demo-");
        if (args.length > 2) {
            String[] parts = args[2].split(":");
            host = parts[0];
            port = Integer.parseInt(parts[1]);
        } else {
            ownServer = new NioFileServer(0, work.resolve("server-storage"));
            ownServer.start();
            port = ownServer.getPort();
        }
        NioFileClient client = new NioFileClient(host, port);
        System.out.printf("NIO file server at %s:%d%n", host, port);
        System.out.printf("Preparing %d files of %d MB...%n", clients, sizeMb);

        List<Path> sources = new ArrayList<>();
        List<String> hashes = new ArrayList<>();
        Random random = new Random(42);
        byte[] chunk = new byte[1024 * 1024];
        for (int i = 1; i <= clients; i++) {
            Path source = work.resolve("demo-file-" + i + ".bin");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var out = Files.newOutputStream(source)) {
                for (int mb = 0; mb < sizeMb; mb++) {
                    random.nextBytes(chunk);
                    digest.update(chunk);
                    out.write(chunk);
                }
            }
            sources.add(source);
            hashes.add(HexFormat.of().formatHex(digest.digest()));
        }

        AtomicBoolean monitoring = new AtomicBoolean(true);
        Thread monitor = new Thread(() -> {
            while (monitoring.get()) {
                try {
                    TransferStats.Snapshot s = client.stats();
                    System.out.printf("  [server] active uploads=%d downloads=%d connections=%d (thread %s)%n",
                            s.activeUploads(), s.activeDownloads(), s.activeConnections() - 1, s.selectorThread());
                    Thread.sleep(150);
                } catch (Exception e) {
                    return;
                }
            }
        }, "demo-monitor");

        ExecutorService pool = Executors.newFixedThreadPool(clients);
        try {
            monitor.start();
            long start = System.nanoTime();
            System.out.println("Uploading all files at the same time...");
            List<Future<FileInfo>> uploads = new ArrayList<>();
            for (int i = 0; i < clients; i++) {
                Path source = sources.get(i);
                uploads.add(pool.submit(() -> client.upload(source, source.getFileName().toString())));
            }
            for (int i = 0; i < clients; i++) {
                FileInfo info = uploads.get(i).get();
                if (!info.sha256().equals(hashes.get(i))) throw new IllegalStateException("Upload hash mismatch");
            }

            System.out.println("Downloading all files at the same time...");
            List<Future<FileInfo>> downloads = new ArrayList<>();
            for (int i = 0; i < clients; i++) {
                String name = sources.get(i).getFileName().toString();
                Path target = work.resolve("downloaded-" + name);
                downloads.add(pool.submit(() -> client.download(name, target)));
            }
            for (Future<FileInfo> download : downloads) download.get();
            double seconds = (System.nanoTime() - start) / 1e9;
            monitoring.set(false);
            monitor.join();

            TransferStats.Snapshot stats = client.stats();
            long totalMb = 2L * clients * sizeMb;
            System.out.println();
            System.out.println("=== Result ===");
            System.out.printf("%d uploads + %d downloads, %d MB moved in %.2f s (%.0f MB/s)%n",
                    clients, clients, totalMb, seconds, totalMb / seconds);
            System.out.println("Every file passed its SHA-256 check.");
            System.out.printf("Peak simultaneous transfers on the server: %d%n", stats.peakConcurrentTransfers());
            System.out.printf("Server I/O threads: 1 (%s) - no thread per client%n", stats.selectorThread());
        } finally {
            monitoring.set(false);
            pool.shutdownNow();
            if (ownServer != null) ownServer.close();
            try (var paths = Files.walk(work)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
