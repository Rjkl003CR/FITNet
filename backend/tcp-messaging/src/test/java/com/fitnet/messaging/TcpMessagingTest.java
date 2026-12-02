package com.fitnet.messaging;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TcpMessagingTest {
    @Test
    @Timeout(10)
    void routesPrivateMessagesOnlyToSenderAndRecipient() throws Exception {
        TcpMessagingServer server = startServer();
        try {
            BlockingQueue<String> aliceMessages = new LinkedBlockingQueue<>();
            BlockingQueue<String> bobMessages = new LinkedBlockingQueue<>();
            BlockingQueue<String> charlieMessages = new LinkedBlockingQueue<>();
            try (TcpMessagingClient alice = connectedClient(server, "alice", aliceMessages);
                 TcpMessagingClient bob = connectedClient(server, "bob", bobMessages);
                 TcpMessagingClient charlie = connectedClient(server, "charlie", charlieMessages)) {
                awaitConnectedCount(server, 3);
                broadcastBarriers(alice, bob, charlie, aliceMessages, bobMessages, charlieMessages);
                String message = message("PRIVATE_MESSAGE", "alice", "bob", null, "Private hello");

                alice.send(message);

                assertEquals(message, aliceMessages.poll(3, TimeUnit.SECONDS));
                assertEquals(message, bobMessages.poll(3, TimeUnit.SECONDS));
                assertNull(charlieMessages.poll(200, TimeUnit.MILLISECONDS));
            }
        } finally {
            stopServer(server);
        }
    }

    @Test
    @Timeout(10)
    void routesGroupMessagesOnlyToJoinedClients() throws Exception {
        TcpMessagingServer server = startServer();
        try {
            BlockingQueue<String> aliceMessages = new LinkedBlockingQueue<>();
            BlockingQueue<String> bobMessages = new LinkedBlockingQueue<>();
            BlockingQueue<String> charlieMessages = new LinkedBlockingQueue<>();
            try (TcpMessagingClient alice = connectedClient(server, "alice", aliceMessages);
                 TcpMessagingClient bob = connectedClient(server, "bob", bobMessages);
                 TcpMessagingClient charlie = connectedClient(server, "charlie", charlieMessages)) {
                awaitConnectedCount(server, 3);
                broadcastBarriers(alice, bob, charlie, aliceMessages, bobMessages, charlieMessages);
                alice.joinGroup("net-lab");
                bob.joinGroup("net-lab");
                charlie.joinGroup("other-group");
                broadcastBarriers(alice, bob, charlie, aliceMessages, bobMessages, charlieMessages);
                String message = message("GROUP_MESSAGE", "alice", null, "net-lab", "Group hello");

                alice.send(message);

                assertEquals(message, aliceMessages.poll(3, TimeUnit.SECONDS));
                assertEquals(message, bobMessages.poll(3, TimeUnit.SECONDS));
                assertNull(charlieMessages.poll(200, TimeUnit.MILLISECONDS));
            }
        } finally {
            stopServer(server);
        }
    }

    @Test
    @Timeout(10)
    void broadcastsPublicMessagesToAllConnectedClients() throws Exception {
        TcpMessagingServer server = startServer();
        try {
            BlockingQueue<String> aliceMessages = new LinkedBlockingQueue<>();
            BlockingQueue<String> bobMessages = new LinkedBlockingQueue<>();
            BlockingQueue<String> charlieMessages = new LinkedBlockingQueue<>();
            try (TcpMessagingClient alice = connectedClient(server, "alice", aliceMessages);
                 TcpMessagingClient bob = connectedClient(server, "bob", bobMessages);
                 TcpMessagingClient charlie = connectedClient(server, "charlie", charlieMessages)) {
                awaitConnectedCount(server, 3);
                broadcastBarriers(alice, bob, charlie, aliceMessages, bobMessages, charlieMessages);
                String message = message("PUBLIC_MESSAGE", "alice", null, null, "Public hello");

                alice.send(message);

                assertEquals(message, aliceMessages.poll(3, TimeUnit.SECONDS));
                assertEquals(message, bobMessages.poll(3, TimeUnit.SECONDS));
                assertEquals(message, charlieMessages.poll(3, TimeUnit.SECONDS));
            }
        } finally {
            stopServer(server);
        }
    }

    @Test
    @Timeout(10)
    void rejectsMalformedInvalidAndUnregisteredMessages() throws Exception {
        TcpMessagingServer server = startServer();
        try {
            BlockingQueue<String> messages = new LinkedBlockingQueue<>();
            try (TcpMessagingClient client = new TcpMessagingClient("127.0.0.1", server.getPort(), messages::add)) {
                awaitConnectedCount(server, 1);
                String valid = message("PUBLIC_MESSAGE", "alice", null, null, "Not registered");
                client.send(valid);
                assertNull(messages.poll(200, TimeUnit.MILLISECONDS));

                client.register("alice");
                client.send("{\"type\":\"PUBLIC_MESSAGE\",\"senderId\":\"alice\",");
                client.send("{\"type\":\"PRIVATE_MESSAGE\",\"messageId\":\"bad\","
                        + "\"senderId\":\"alice\",\"senderName\":\"Alice\",\"receiverId\":null,"
                        + "\"content\":\"missing timestamp\"}");
                client.send(message("PUBLIC_MESSAGE", "mallory", null, null, "Spoofed sender"));
                client.send(message("PRIVATE_MESSAGE", "alice", null, null, "Missing recipient"));
                client.send(message("GROUP_MESSAGE", "alice", null, null, "Missing group"));
                client.send(message("SYSTEM", "alice", null, null, "Unsupported system frame"));
                assertNull(messages.poll(300, TimeUnit.MILLISECONDS));

                String validAfterInvalid = message("PUBLIC_MESSAGE", "alice", null, null, "Still working");
                client.send(validAfterInvalid);
                assertEquals(validAfterInvalid, messages.poll(3, TimeUnit.SECONDS));
            }
        } finally {
            stopServer(server);
        }
    }

    @Test
    @Timeout(10)
    void reassemblesFragmentedUtf8AndCoalescedFramesOverSocketChannel() throws Exception {
        TcpMessagingServer server = startServer();
        try {
            BlockingQueue<String> receiverMessages = new LinkedBlockingQueue<>();
            try (TcpMessagingClient receiver = connectedClient(server, "receiver", receiverMessages);
                 SocketChannel rawSender = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.getPort()))) {
                awaitConnectedCount(server, 2);
                String register = "{\"type\":\"REGISTER\",\"userId\":\"sender\"}\n";
                writeFully(rawSender, ByteBuffer.wrap(register.getBytes(StandardCharsets.UTF_8)));

                String first = message("PUBLIC_MESSAGE", "sender", null, null, "Split UTF-8: \u2713");
                String second = message("PUBLIC_MESSAGE", "sender", null, null, "Coalesced line");
                byte[] combined = (first + "\n" + second + "\n").getBytes(StandardCharsets.UTF_8);
                int utf8CharacterIndex = first.indexOf('\u2713');
                int splitIndex = first.substring(0, utf8CharacterIndex).getBytes(StandardCharsets.UTF_8).length + 1;

                writeFully(rawSender, ByteBuffer.wrap(combined, 0, splitIndex));
                assertNull(receiverMessages.poll(150, TimeUnit.MILLISECONDS));

                writeFully(rawSender, ByteBuffer.wrap(combined, splitIndex, combined.length - splitIndex));
                assertEquals(first, receiverMessages.poll(3, TimeUnit.SECONDS));
                assertEquals(second, receiverMessages.poll(3, TimeUnit.SECONDS));
            }
        } finally {
            stopServer(server);
        }
    }

    @Test
    @Timeout(10)
    void continuesServingRemainingClientsAfterAbruptDisconnect() throws Exception {
        TcpMessagingServer server = startServer();
        try {
            BlockingQueue<String> survivorMessages = new LinkedBlockingQueue<>();
            TcpMessagingClient transientClient = connectedClient(server, "transient", ignored -> {});
            try (TcpMessagingClient survivor = connectedClient(server, "survivor", survivorMessages)) {
                awaitConnectedCount(server, 2);
                transientClient.close();
                assertFalse(transientClient.isConnected());
                awaitConnectedCount(server, 1);

                String message = message("PUBLIC_MESSAGE", "survivor", null, null, "Still connected");
                survivor.send(message);
                assertEquals(message, survivorMessages.poll(3, TimeUnit.SECONDS));
            } finally {
                transientClient.close();
            }
            awaitConnectedCount(server, 0);
        } finally {
            stopServer(server);
        }
    }

    private static TcpMessagingServer startServer() throws InterruptedException {
        TcpMessagingServer server = new TcpMessagingServer(0);
        Thread.ofVirtual().name("tcp-nio-test-server").start(server::startUnchecked);
        awaitPort(server);
        return server;
    }

    private static void stopServer(TcpMessagingServer server) throws InterruptedException {
        server.close();
    }

    private static TcpMessagingClient connectedClient(TcpMessagingServer server, String userId,
                                                       java.util.function.Consumer<String> receiver) throws Exception {
        TcpMessagingClient client = new TcpMessagingClient("127.0.0.1", server.getPort(), receiver);
        client.register(userId);
        return client;
    }

    private static TcpMessagingClient connectedClient(TcpMessagingServer server, String userId,
                                                       BlockingQueue<String> receiver) throws Exception {
        return connectedClient(server, userId, receiver::add);
    }

    private static String message(String type, String senderId, String receiverId, String groupId, String content) {
        return "{\"messageId\":\"m-" + senderId + "\",\"type\":\"" + type
                + "\",\"senderId\":\"" + senderId + "\",\"senderName\":\"" + senderId
                + "\",\"receiverId\":" + jsonString(receiverId)
                + ",\"groupId\":" + jsonString(groupId)
                + ",\"content\":\"" + content
                + "\",\"timestamp\":\"2026-11-28T10:00:00Z\"}";
    }

    private static String jsonString(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    private static void writeFully(SocketChannel channel, ByteBuffer buffer) throws Exception {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private static void broadcastBarriers(TcpMessagingClient alice, TcpMessagingClient bob,
                                          TcpMessagingClient charlie, BlockingQueue<String> aliceMessages,
                                          BlockingQueue<String> bobMessages, BlockingQueue<String> charlieMessages)
            throws Exception {
        String[] senders = {"alice", "bob", "charlie"};
        TcpMessagingClient[] clients = {alice, bob, charlie};
            List<BlockingQueue<String>> queues = List.of(aliceMessages, bobMessages, charlieMessages);
        for (int sender = 0; sender < clients.length; sender++) {
            String barrier = message("PUBLIC_MESSAGE", senders[sender], null, null, "registration barrier");
            clients[sender].send(barrier);
            for (BlockingQueue<String> queue : queues) {
                assertEquals(barrier, queue.poll(3, TimeUnit.SECONDS));
            }
        }
    }

    private static void awaitPort(TcpMessagingServer server) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (server.getPort() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(server.getPort() > 0);
    }

    private static void awaitConnectedCount(TcpMessagingServer server, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (server.getConnectedClientCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, server.getConnectedClientCount());
    }
}
