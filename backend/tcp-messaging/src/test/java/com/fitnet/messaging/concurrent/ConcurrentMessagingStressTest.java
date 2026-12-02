package com.fitnet.messaging.concurrent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConcurrentMessagingStressTest {
    @Test
    @Timeout(15)
    void preservesEveryMessageDuringSimultaneousSending() throws Exception {
        int senderCount = 4;
        int messagesPerSender = 25;
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, senderCount + 1);
        Thread serverThread = startServer(server, "concurrent-stress-server");
        List<Socket> sockets = new ArrayList<>();

        try {
            awaitRunning(server);
            Socket receiver = joinedClient(server, "receiver");
            sockets.add(receiver);
            BufferedReader receiverInput = reader(receiver);

            List<Socket> senders = new ArrayList<>();
            for (int index = 0; index < senderCount; index++) {
                Socket sender = joinedClient(server, "sender" + index);
                senders.add(sender);
                sockets.add(sender);
            }
            awaitRegisteredCount(server, senderCount + 1);

            CountDownLatch ready = new CountDownLatch(senderCount);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> sends = new ArrayList<>();
            try (ExecutorService executor = Executors.newFixedThreadPool(senderCount)) {
                for (int senderIndex = 0; senderIndex < senderCount; senderIndex++) {
                    int currentSender = senderIndex;
                    Socket socket = senders.get(senderIndex);
                    sends.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        for (int messageIndex = 0; messageIndex < messagesPerSender; messageIndex++) {
                            writeLine(socket, "CHAT|message-" + currentSender + "-" + messageIndex);
                        }
                        return null;
                    }));
                }
                assertTrue(ready.await(3, TimeUnit.SECONDS));
                start.countDown();
                for (Future<?> send : sends) {
                    send.get(5, TimeUnit.SECONDS);
                }
            }

            Set<String> actual = new HashSet<>();
            int expectedCount = senderCount * messagesPerSender;
            for (int index = 0; index < expectedCount; index++) {
                actual.add(receiverInput.readLine());
            }

            Set<String> expected = new HashSet<>();
            for (int senderIndex = 0; senderIndex < senderCount; senderIndex++) {
                for (int messageIndex = 0; messageIndex < messagesPerSender; messageIndex++) {
                    expected.add("CHAT|sender" + senderIndex
                            + "|message-" + senderIndex + "-" + messageIndex);
                }
            }
            assertEquals(expected, actual);
        } finally {
            closeAll(sockets);
            server.close();
            serverThread.join(3000);
        }
    }

    @Test
    @Timeout(10)
    void continuesAfterAbruptClientDisconnect() throws Exception {
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, 2);
        Thread serverThread = startServer(server, "concurrent-abrupt-close-server");

        try {
            awaitRunning(server);
            Socket failedClient = joinedClient(server, "failed-client");
            try (Socket survivor = joinedClient(server, "survivor");
                 BufferedReader survivorInput = reader(survivor)) {
                awaitRegisteredCount(server, 2);
                failedClient.setSoLinger(true, 0);
                failedClient.close();
                awaitRegisteredCount(server, 1);

                writeLine(survivor, "CHAT|still working");
                assertEquals("CHAT|survivor|still working", survivorInput.readLine());
                assertEquals(Set.of("survivor"), server.getRegisteredUsernames());
            }
        } finally {
            server.close();
            serverThread.join(3000);
        }
    }

    @Test
    @Timeout(10)
    void queuesConnectionsWhenFixedPoolIsSaturated() throws Exception {
        ConcurrentMessagingServer server = new ConcurrentMessagingServer(0, 2);
        Thread serverThread = startServer(server, "concurrent-saturation-server");
        List<Socket> sockets = new ArrayList<>();

        try {
            awaitRunning(server);
            Socket first = joinedClient(server, "first");
            Socket second = joinedClient(server, "second");
            Socket third = joinedClient(server, "third");
            Socket fourth = joinedClient(server, "fourth");
            sockets.addAll(List.of(first, second, third, fourth));

            awaitConnectedCount(server, 4);
            awaitRegisteredCount(server, 2);
            assertEquals(Set.of("first", "second"), server.getRegisteredUsernames());

            first.close();
            awaitUser(server, "third");
            assertEquals(2, server.getRegisteredClientCount());

            second.close();
            awaitUser(server, "fourth");
            assertEquals(Set.of("third", "fourth"), server.getRegisteredUsernames());
        } finally {
            closeAll(sockets);
            server.close();
            serverThread.join(3000);
        }
    }

    private static Thread startServer(ConcurrentMessagingServer server, String name) {
        return Thread.ofPlatform().name(name).start(() -> {
            try {
                server.start();
            } catch (Exception error) {
                if (server.isRunning()) {
                    throw new IllegalStateException(error);
                }
            }
        });
    }

    private static Socket joinedClient(ConcurrentMessagingServer server, String username)
            throws Exception {
        Socket socket = new Socket("127.0.0.1", server.getPort());
        socket.setSoTimeout(5000);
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

    private static void awaitRunning(ConcurrentMessagingServer server) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!server.isRunning() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(server.isRunning());
    }

    private static void awaitRegisteredCount(ConcurrentMessagingServer server, int expected)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (server.getRegisteredClientCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, server.getRegisteredClientCount());
    }

    private static void awaitConnectedCount(ConcurrentMessagingServer server, int expected)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (server.getConnectedClientCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, server.getConnectedClientCount());
    }

    private static void awaitUser(ConcurrentMessagingServer server, String username)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!server.getRegisteredUsernames().contains(username)
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(server.getRegisteredUsernames().contains(username));
    }

    private static void closeAll(List<Socket> sockets) {
        for (Socket socket : sockets) {
            try {
                socket.close();
            } catch (Exception ignored) {
                // Test cleanup only.
            }
        }
    }
}
