package com.fitnet.messaging.concurrent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.Socket;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConcurrentMessagingServerTest {
    @Test
    @Timeout(10)
    void acceptsMultipleClientsThroughExecutorWorkers() throws Exception {
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, 5);
        Thread serverThread = Thread.ofPlatform()
                .name("concurrent-server-test")
                .start(() -> startUnchecked(server));

        try {
            awaitRunning(server);
            try (Socket first = new Socket("127.0.0.1", server.getPort());
                 Socket second = new Socket("127.0.0.1", server.getPort());
                 Socket third = new Socket("127.0.0.1", server.getPort())) {
                awaitClientCount(server, 3);
                assertEquals(3, server.getConnectedClientCount());
            }
            awaitClientCount(server, 0);
        } finally {
            server.close();
            serverThread.join(3000);
        }

        assertFalse(serverThread.isAlive());
        assertFalse(server.isRunning());
    }

    @Test
    void validatesConfiguration() {
        assertThrows(IllegalArgumentException.class,
                () -> new ConcurrentMessagingServer(-1, 1));
        assertThrows(IllegalArgumentException.class,
                () -> new ConcurrentMessagingServer(6001, 0));
    }

    @Test
    @Timeout(10)
    void registersUniqueUsernamesAndRemovesThemOnDisconnect() throws Exception {
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, 3);
        Thread serverThread = Thread.ofPlatform()
                .name("concurrent-registry-test")
                .start(() -> startUnchecked(server));

        try {
            awaitRunning(server);
            try (Socket alice = joinedClient(server, "alice");
                 Socket bob = joinedClient(server, "bob");
                 Socket duplicateAlice = joinedClient(server, "alice")) {
                awaitRegisteredCount(server, 2);
                assertEquals(Set.of("alice", "bob"), server.getRegisteredUsernames());
            }
            awaitRegisteredCount(server, 0);
        } finally {
            server.close();
            serverThread.join(3000);
        }
    }

    @Test
    @Timeout(10)
    void broadcastsChatFromOneWorkerToAllRegisteredClients() throws Exception {
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, 3);
        Thread serverThread = Thread.ofPlatform()
                .name("concurrent-broadcast-test")
                .start(() -> startUnchecked(server));

        try {
            awaitRunning(server);
            try (Socket alice = joinedClient(server, "alice");
                 Socket bob = joinedClient(server, "bob");
                 Socket charlie = joinedClient(server, "charlie");
                 BufferedReader aliceInput = reader(alice);
                 BufferedReader bobInput = reader(bob);
                 BufferedReader charlieInput = reader(charlie)) {
                awaitRegisteredCount(server, 3);
                writeLine(alice, "CHAT|Hello everyone");

                String expected = "CHAT|alice|Hello everyone";
                assertEquals(expected, aliceInput.readLine());
                assertEquals(expected, bobInput.readLine());
                assertEquals(expected, charlieInput.readLine());
            }
        } finally {
            server.close();
            serverThread.join(3000);
        }
    }

    private static void startUnchecked(ConcurrentMessagingServer server) {
        try {
            server.start();
        } catch (Exception error) {
            if (server.isRunning()) {
                throw new IllegalStateException(error);
            }
        }
    }

    private static void awaitRunning(ConcurrentMessagingServer server) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!server.isRunning() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(server.isRunning());
        assertTrue(server.getPort() > 0);
    }

    private static void awaitClientCount(ConcurrentMessagingServer server, int expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (server.getConnectedClientCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, server.getConnectedClientCount());
    }

    private static Socket joinedClient(ConcurrentMessagingServer server, String username)
            throws Exception {
        Socket socket = new Socket("127.0.0.1", server.getPort());
        socket.setSoTimeout(3000);
        writeLine(socket, "JOIN|" + username);
        return socket;
    }

    private static void writeLine(Socket socket, String line) throws Exception {
        socket.getOutputStream().write((line + "\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
    }

    private static BufferedReader reader(Socket socket) throws Exception {
        return new BufferedReader(new InputStreamReader(
                socket.getInputStream(), StandardCharsets.UTF_8));
    }

    private static void awaitRegisteredCount(ConcurrentMessagingServer server, int expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (server.getRegisteredClientCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, server.getRegisteredClientCount());
    }
}
