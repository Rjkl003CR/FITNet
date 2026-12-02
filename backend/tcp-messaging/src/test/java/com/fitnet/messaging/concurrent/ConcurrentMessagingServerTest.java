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

    @Test
    @Timeout(10)
    void rejectsInvalidJoinAndDuplicateUsernameWithProtocolErrors() throws Exception {
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, 3);
        Thread serverThread = startServerThread(server, "concurrent-join-errors-test");

        try {
            awaitRunning(server);
            try (Socket alice = joinedClient(server, "alice");
                 Socket duplicate = rawClient(server);
                 Socket invalid = rawClient(server);
                 BufferedReader duplicateInput = reader(duplicate);
                 BufferedReader invalidInput = reader(invalid)) {
                awaitRegisteredCount(server, 1);

                writeLine(duplicate, "JOIN|alice");
                assertEquals("ERROR|USERNAME_TAKEN", duplicateInput.readLine());

                writeLine(invalid, "CHAT|joined too early");
                assertEquals("ERROR|JOIN_REQUIRED", invalidInput.readLine());
                assertEquals(1, server.getRegisteredClientCount());
            }
        } finally {
            server.close();
            serverThread.join(3000);
        }
    }

    @Test
    @Timeout(10)
    void reportsInvalidCommandsAndHandlesQuitWithoutAffectingOtherClients() throws Exception {
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, 2);
        Thread serverThread = startServerThread(server, "concurrent-command-errors-test");

        try {
            awaitRunning(server);
            try (Socket alice = joinedClient(server, "alice");
                 Socket bob = joinedClient(server, "bob");
                 BufferedReader aliceInput = reader(alice);
                 BufferedReader bobInput = reader(bob)) {
                awaitRegisteredCount(server, 2);

                writeLine(alice, "CHAT|   ");
                assertEquals("ERROR|EMPTY_MESSAGE", aliceInput.readLine());
                writeLine(alice, "NOT_A_COMMAND");
                assertEquals("ERROR|UNKNOWN_COMMAND", aliceInput.readLine());

                writeLine(alice, "QUIT");
                awaitRegisteredCount(server, 1);
                assertEquals(Set.of("bob"), server.getRegisteredUsernames());

                writeLine(bob, "CHAT|Still connected");
                assertEquals("CHAT|bob|Still connected", bobInput.readLine());
            }
        } finally {
            server.close();
            serverThread.join(3000);
        }
    }

    @Test
    @Timeout(10)
    void rejectsOversizedCommandAndContinuesServingClient() throws Exception {
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, 1);
        Thread serverThread = startServerThread(server, "concurrent-command-limit-test");

        try {
            awaitRunning(server);
            try (Socket alice = joinedClient(server, "alice");
                 BufferedReader input = reader(alice)) {
                awaitRegisteredCount(server, 1);
                writeLine(alice, "X".repeat(ClientConnectionTask.MAX_COMMAND_CHARACTERS + 1));
                assertEquals("ERROR|COMMAND_TOO_LARGE", input.readLine());

                writeLine(alice, "CHAT|After error");
                assertEquals("CHAT|alice|After error", input.readLine());
            }
        } finally {
            server.close();
            serverThread.join(3000);
        }
    }

    @Test
    @Timeout(10)
    void gracefullyNotifiesClientsAndTerminatesWorkers() throws Exception {
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, 3);
        Thread serverThread = startServerThread(server, "concurrent-shutdown-test");

        awaitRunning(server);
        try (Socket alice = joinedClient(server, "alice");
             Socket bob = joinedClient(server, "bob");
             Socket waitingToJoin = rawClient(server);
             BufferedReader aliceInput = reader(alice);
             BufferedReader bobInput = reader(bob)) {
            awaitRegisteredCount(server, 2);
            awaitClientCount(server, 3);

            server.close();

            assertEquals("SERVER|SHUTDOWN", aliceInput.readLine());
            assertEquals("SERVER|SHUTDOWN", bobInput.readLine());
        }

        serverThread.join(3000);
        assertFalse(serverThread.isAlive());
        assertFalse(server.isRunning());
        assertTrue(server.isTerminated());
        assertEquals(0, server.getConnectedClientCount());
        assertEquals(0, server.getRegisteredClientCount());
    }

    @Test
    void closeIsIdempotentAndClosedServerCannotRestart() {
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, 1);

        server.close();
        server.close();

        assertTrue(server.isTerminated());
        assertThrows(IllegalStateException.class, server::start);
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

    private static Thread startServerThread(ConcurrentMessagingServer server, String name) {
        return Thread.ofPlatform().name(name).start(() -> startUnchecked(server));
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
        Socket socket = rawClient(server);
        writeLine(socket, "JOIN|" + username);
        return socket;
    }

    private static Socket rawClient(ConcurrentMessagingServer server) throws Exception {
        Socket socket = new Socket("127.0.0.1", server.getPort());
        socket.setSoTimeout(3000);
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
