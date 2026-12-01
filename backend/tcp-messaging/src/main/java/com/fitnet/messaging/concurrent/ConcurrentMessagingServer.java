package com.fitnet.messaging.concurrent;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Blocking TCP server that demonstrates managed, concurrent client handling.
 *
 * <p>The accept loop only accepts sockets. Every connected client is delegated
 * to a fixed-size {@link ExecutorService}, keeping slow clients from blocking
 * new connections. Registered clients can exchange line-delimited chat
 * messages through thread-safe per-client writers.</p>
 */
public final class ConcurrentMessagingServer implements AutoCloseable {
    public static final int DEFAULT_PORT = 6001;
    public static final int DEFAULT_POOL_SIZE = 20;

    private final int port;
    private final ExecutorService clientExecutor;
    private final Set<Socket> connectedSockets = ConcurrentHashMap.newKeySet();
    private final ClientRegistry clientRegistry = new ClientRegistry();
    private final MessageBroadcaster broadcaster = new MessageBroadcaster(clientRegistry);
    private final Object lifecycleLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile boolean running;
    private volatile int boundPort;
    private volatile ServerSocket serverSocket;

    public ConcurrentMessagingServer(int port, int poolSize) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Port must be between 0 and 65535.");
        }
        if (poolSize < 1) {
            throw new IllegalArgumentException("Pool size must be at least 1.");
        }
        this.port = port;
        this.clientExecutor = Executors.newFixedThreadPool(
                poolSize, new ClientThreadFactory());
    }

    public ConcurrentMessagingServer(int port) {
        this(port, DEFAULT_POOL_SIZE);
    }

    /** Starts the blocking accept loop. Call this method from a server thread. */
    public void start() throws IOException {
        synchronized (lifecycleLock) {
            if (closed.get()) {
                throw new IllegalStateException("Concurrent messaging server is closed.");
            }
            if (running || serverSocket != null) {
                throw new IllegalStateException("Concurrent messaging server is already running.");
            }
            ServerSocket openedSocket = new ServerSocket();
            try {
                openedSocket.bind(new InetSocketAddress(port));
            } catch (IOException error) {
                closeQuietly(openedSocket);
                throw error;
            }
            serverSocket = openedSocket;
            boundPort = openedSocket.getLocalPort();
            running = true;
        }

        System.out.println("FITNet concurrent messaging server listening on port " + boundPort);
        try {
            acceptClients();
        } finally {
            running = false;
        }
    }

    public int getPort() {
        int current = boundPort;
        return current == 0 ? port : current;
    }

    public int getConnectedClientCount() {
        connectedSockets.removeIf(Socket::isClosed);
        return connectedSockets.size();
    }

    public int getRegisteredClientCount() {
        return clientRegistry.size();
    }

    public Set<String> getRegisteredUsernames() {
        return clientRegistry.usernames();
    }

    public boolean isRunning() {
        return running;
    }

    private void acceptClients() throws IOException {
        while (running) {
            try {
                Socket client = Objects.requireNonNull(serverSocket).accept();
                connectedSockets.add(client);
                try {
                    clientExecutor.execute(new ClientConnectionTask(
                            client, clientRegistry, broadcaster,
                            () -> connectedSockets.remove(client)));
                } catch (RuntimeException error) {
                    connectedSockets.remove(client);
                    closeQuietly(client);
                    if (!running || clientExecutor.isShutdown()) {
                        return;
                    }
                    throw error;
                }
            } catch (SocketException error) {
                if (running) {
                    throw error;
                }
                return;
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running = false;
        ServerSocket socketToClose;
        synchronized (lifecycleLock) {
            socketToClose = serverSocket;
            serverSocket = null;
        }
        closeQuietly(socketToClose);

        for (ClientConnectionTask client : clientRegistry.clients()) {
            client.sendMessage("SERVER|SHUTDOWN");
        }
        for (Socket socket : connectedSockets) {
            closeQuietly(socket);
        }
        connectedSockets.clear();
        clientExecutor.shutdown();
        try {
            if (!clientExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                clientExecutor.shutdownNow();
            }
        } catch (InterruptedException ignored) {
            clientExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public boolean isTerminated() {
        return clientExecutor.isTerminated();
    }

    /** Runs the executor-based demonstration server until the process stops. */
    public static void main(String[] args) throws IOException {
        int configuredPort = Integer.getInteger("concurrent.port", DEFAULT_PORT);
        int configuredPoolSize = Integer.getInteger(
                "concurrent.pool.size", DEFAULT_POOL_SIZE);
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(
                configuredPort, configuredPoolSize);
        Runtime.getRuntime().addShutdownHook(new Thread(
                server::close, "fitnet-concurrent-shutdown"));
        server.start();
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // The resource is already closing or closed.
        }
    }

    private static final class ClientThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task,
                    "fitnet-client-worker-" + sequence.incrementAndGet());
            thread.setDaemon(false);
            return thread;
        }
    }
}
