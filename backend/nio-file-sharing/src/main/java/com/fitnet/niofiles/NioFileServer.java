package com.fitnet.niofiles;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Non-blocking file sharing server built on Java NIO.
 *
 * <p>A single thread runs a {@link Selector} loop over a non-blocking
 * {@link ServerSocketChannel} and every client {@link SocketChannel}. Each
 * connection is a {@link TransferSession} state machine, so any number of
 * uploads and downloads progress at the same time without a thread per client:
 * a slow or stalled client only ever occupies its own session.</p>
 *
 * <ul>
 *   <li>Uploads are read into one shared direct {@link ByteBuffer}, hashed with
 *       SHA-256 and written to a hidden {@code .part} file, then atomically moved
 *       into place so a half-written file is never listed.</li>
 *   <li>Downloads use zero-copy {@code FileChannel.transferTo}, resuming at the
 *       saved position after every partial write.</li>
 * </ul>
 */
public final class NioFileServer implements AutoCloseable {
    public static final String THREAD_NAME = "fitnet-nio-file-selector";
    public static final long DEFAULT_MAX_FILE_BYTES = 500L * 1024 * 1024;
    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(30);
    private static final long SELECT_TIMEOUT_MILLIS = 250;

    private final String bindHost;
    private final int port;
    private final Path storage;
    private final long maxFileBytes;
    private final long idleTimeoutMillis;

    private final Map<String, FileInfo> index = new ConcurrentHashMap<>();
    private final TransferStats stats = new TransferStats();
    /** Only touched by the selector thread. */
    private final Set<TransferSession> sessions = new HashSet<>();
    private final ByteBuffer ioBuffer = ByteBuffer.allocateDirect(FileProtocol.CHUNK_BYTES);

    private volatile boolean running;
    private Selector selector;
    private ServerSocketChannel serverChannel;
    private Thread selectorThread;
    private CountDownLatch stopped;

    public NioFileServer(int port, Path storage) {
        this("127.0.0.1", port, storage, DEFAULT_MAX_FILE_BYTES, DEFAULT_IDLE_TIMEOUT);
    }

    public NioFileServer(String bindHost, int port, Path storage, long maxFileBytes, Duration idleTimeout) {
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Port must be between 0 and 65535");
        if (maxFileBytes < 0) throw new IllegalArgumentException("maxFileBytes must not be negative");
        this.bindHost = bindHost;
        this.port = port;
        this.storage = storage.toAbsolutePath().normalize();
        this.maxFileBytes = maxFileBytes;
        this.idleTimeoutMillis = idleTimeout.toMillis();
    }

    public synchronized void start() throws IOException {
        if (running) return;
        Files.createDirectories(storage);
        loadIndex();
        selector = Selector.open();
        try {
            serverChannel = ServerSocketChannel.open();
            serverChannel.configureBlocking(false);
            serverChannel.bind(new InetSocketAddress(bindHost, port), 128);
            serverChannel.register(selector, SelectionKey.OP_ACCEPT);
        } catch (IOException e) {
            closeQuietly(serverChannel);
            closeQuietly(selector);
            throw e;
        }
        running = true;
        stopped = new CountDownLatch(1);
        selectorThread = new Thread(this::runLoop, THREAD_NAME);
        selectorThread.setDaemon(true);
        stats.selectorThread(THREAD_NAME);
        selectorThread.start();
    }

    public synchronized int getPort() {
        if (serverChannel == null) throw new IllegalStateException("Server has not started");
        try {
            return ((InetSocketAddress) serverChannel.getLocalAddress()).getPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public Path storageDirectory() { return storage; }

    public TransferStats stats() { return stats; }

    // ---------------------------------------------------------- event loop

    private void runLoop() {
        try {
            while (running) {
                selector.select(SELECT_TIMEOUT_MILLIS);
                Iterator<SelectionKey> keys = selector.selectedKeys().iterator();
                while (keys.hasNext()) {
                    SelectionKey key = keys.next();
                    keys.remove();
                    if (!key.isValid()) continue;
                    if (key.isAcceptable()) {
                        accept();
                    } else {
                        dispatch(key);
                    }
                }
                closeIdleSessions();
            }
        } catch (IOException | RuntimeException e) {
            if (running) System.err.println("NIO file server stopped unexpectedly: " + e);
        } finally {
            for (TransferSession session : new ArrayList<>(sessions)) session.close();
            closeQuietly(serverChannel);
            closeQuietly(selector);
            stopped.countDown();
        }
    }

    private void accept() throws IOException {
        SocketChannel client;
        while ((client = serverChannel.accept()) != null) {
            client.configureBlocking(false);
            SelectionKey key = client.register(selector, SelectionKey.OP_READ);
            TransferSession session = new TransferSession(this, client, key);
            key.attach(session);
            sessions.add(session);
            stats.connectionOpened();
        }
    }

    private static void dispatch(SelectionKey key) {
        TransferSession session = (TransferSession) key.attachment();
        try {
            if (key.isReadable()) session.onReadable();
            if (key.isValid() && key.isWritable()) session.onWritable();
        } catch (IOException | RuntimeException e) {
            session.close();
        }
    }

    private void closeIdleSessions() {
        long now = System.currentTimeMillis();
        for (TransferSession session : new ArrayList<>(sessions)) {
            boolean drainExpired = session.state() == TransferSession.State.DRAIN && now > session.drainDeadline();
            if (drainExpired || now - session.lastActivity() > idleTimeoutMillis) session.close();
        }
    }

    // ------------------------------------------------- session callbacks

    Path storage() { return storage; }

    Map<String, FileInfo> index() { return index; }

    long maxFileBytes() { return maxFileBytes; }

    ByteBuffer ioBuffer() { return ioBuffer; }

    void sessionClosed(TransferSession session) {
        if (sessions.remove(session)) stats.connectionClosed();
    }

    // ------------------------------------------------------------ startup

    /** Indexes files already in storage and removes leftovers from interrupted uploads. */
    private void loadIndex() throws IOException {
        index.clear();
        try (Stream<Path> files = Files.list(storage)) {
            for (Path path : files.toList()) {
                String name = path.getFileName().toString();
                if (name.startsWith(".") && name.endsWith(".part")) {
                    Files.deleteIfExists(path);
                } else if (Files.isRegularFile(path) && FileProtocol.isSafeFileName(name)) {
                    index.put(name, new FileInfo(name, Files.size(path), sha256(path)));
                }
            }
        }
    }

    private static String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(path), digest)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ----------------------------------------------------------- shutdown

    @Override
    public void close() {
        Thread thread;
        CountDownLatch latch;
        synchronized (this) {
            if (!running) return;
            running = false;
            thread = selectorThread;
            latch = stopped;
            selector.wakeup();
        }
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) thread.interrupt();
            thread.join(1_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) return;
        try { closeable.close(); } catch (Exception ignored) { }
    }

    /**
     * Runs a standalone server. System properties: {@code nio.files.bind}
     * (default 127.0.0.1; use 0.0.0.0 to share on the LAN), {@code nio.files.port}
     * (default 5005), {@code nio.files.storage} and {@code nio.files.max-bytes}.
     */
    public static void main(String[] args) throws Exception {
        NioFileServer server = new NioFileServer(
                System.getProperty("nio.files.bind", "127.0.0.1"),
                Integer.getInteger("nio.files.port", FileProtocol.DEFAULT_PORT),
                defaultStorage(),
                Long.getLong("nio.files.max-bytes", DEFAULT_MAX_FILE_BYTES),
                DEFAULT_IDLE_TIMEOUT);
        server.start();
        CountDownLatch shutdown = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            shutdown.countDown();
        }));
        System.out.println("FITNet NIO file server listening on " + server.bindHost + ":" + server.getPort()
                + " (selector thread: " + THREAD_NAME + ")");
        System.out.println("Storage: " + server.storageDirectory());
        shutdown.await();
    }

    /** {@code nio.files.storage}, or {@code <tmp>/fitnet-nio-files} so runs never write into the repo. */
    public static Path defaultStorage() {
        String configured = System.getProperty("nio.files.storage");
        return configured != null && !configured.isBlank()
                ? Path.of(configured)
                : Path.of(System.getProperty("java.io.tmpdir"), "fitnet-nio-files");
    }
}
