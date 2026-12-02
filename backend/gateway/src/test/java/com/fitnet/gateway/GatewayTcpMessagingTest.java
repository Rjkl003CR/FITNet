package com.fitnet.gateway;

import com.fitnet.messaging.TcpMessagingServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GatewayTcpMessagingTest {
    private TcpMessagingServer tcpServer;
    private Thread tcpThread;
    private GatewayServer gateway;
    private WebSocket alice;
    private WebSocket bob;
    private WebSocket charlie;
    private MessageListener aliceMessages;
    private MessageListener bobMessages;
    private MessageListener charlieMessages;
    private String previousTcpHost;
    private String previousTcpPort;

    @BeforeEach
    void startServices() throws Exception {
        previousTcpHost = System.getProperty("tcp.host");
        previousTcpPort = System.getProperty("tcp.port");
        tcpServer = new TcpMessagingServer(0);
        tcpThread = Thread.ofVirtual().name("gateway-test-tcp-server").start(() -> {
            try {
                tcpServer.start();
            } catch (IOException error) {
                throw new IllegalStateException("TCP test server failed.", error);
            }
        });
        awaitTcpPort(tcpServer);

        System.setProperty("tcp.host", "127.0.0.1");
        System.setProperty("tcp.port", Integer.toString(tcpServer.getPort()));
        gateway = new GatewayServer(0, "http://localhost:3000", null);
        gateway.start();

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        aliceMessages = new MessageListener();
        bobMessages = new MessageListener();
        charlieMessages = new MessageListener();
        alice = connect(client, gateway.getWebSocketPort(), aliceMessages);
        bob = connect(client, gateway.getWebSocketPort(), bobMessages);
        charlie = connect(client, gateway.getWebSocketPort(), charlieMessages);
        alice.sendText("{\"type\":\"REGISTER\",\"userId\":\"alice\"}", true).join();
        bob.sendText("{\"type\":\"REGISTER\",\"userId\":\"bob\"}", true).join();
        charlie.sendText("{\"type\":\"REGISTER\",\"userId\":\"charlie\"}", true).join();
        awaitTcpClientCount(3);
        broadcastBarrier(alice, "alice", aliceMessages, bobMessages, charlieMessages);
        broadcastBarrier(bob, "bob", aliceMessages, bobMessages, charlieMessages);
        broadcastBarrier(charlie, "charlie", aliceMessages, bobMessages, charlieMessages);
    }

    @AfterEach
    void stopServices() throws Exception {
        closeWebSocket(alice);
        closeWebSocket(bob);
        closeWebSocket(charlie);
        if (gateway != null) {
            gateway.close();
        }
        if (tcpServer != null) {
            tcpServer.close();
        }
        if (tcpThread != null) {
            tcpThread.join(3000);
        }
        restoreProperty("tcp.host", previousTcpHost);
        restoreProperty("tcp.port", previousTcpPort);
    }

    @Test
    @Timeout(15)
    void routesBrowserWebSocketMessagesThroughGatewayAndTcpBroker() throws Exception {
        String privateMessage = message("PRIVATE_MESSAGE", "alice", "bob", null, "Private over WebSocket");
        alice.sendText(privateMessage, true).join();
        assertEquals(privateMessage, aliceMessages.poll(3, TimeUnit.SECONDS));
        assertEquals(privateMessage, bobMessages.poll(3, TimeUnit.SECONDS));
        assertNull(charlieMessages.poll(200, TimeUnit.MILLISECONDS));

        alice.sendText("{\"type\":\"JOIN_GROUP\",\"groupId\":\"net-lab\"}", true).join();
        broadcastBarrier(alice, "alice", aliceMessages, bobMessages, charlieMessages);
        bob.sendText("{\"type\":\"JOIN_GROUP\",\"groupId\":\"net-lab\"}", true).join();
        broadcastBarrier(bob, "bob", aliceMessages, bobMessages, charlieMessages);
        charlie.sendText("{\"type\":\"JOIN_GROUP\",\"groupId\":\"other-group\"}", true).join();
        broadcastBarrier(charlie, "charlie", aliceMessages, bobMessages, charlieMessages);
        String groupMessage = message("GROUP_MESSAGE", "alice", null, "net-lab", "Group over WebSocket");
        alice.sendText(groupMessage, true).join();
        assertEquals(groupMessage, aliceMessages.poll(3, TimeUnit.SECONDS));
        assertEquals(groupMessage, bobMessages.poll(3, TimeUnit.SECONDS));
        assertNull(charlieMessages.poll(200, TimeUnit.MILLISECONDS));

        String publicMessage = message("PUBLIC_MESSAGE", "alice", null, null, "Public over WebSocket");
        alice.sendText(publicMessage, true).join();
        assertEquals(publicMessage, aliceMessages.poll(3, TimeUnit.SECONDS));
        assertEquals(publicMessage, bobMessages.poll(3, TimeUnit.SECONDS));
        assertEquals(publicMessage, charlieMessages.poll(3, TimeUnit.SECONDS));
    }

    private static WebSocket connect(HttpClient client, int port, MessageListener listener) throws Exception {
        URI uri = URI.create("ws://127.0.0.1:" + port + "/ws/chat");
        return client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(3))
                .buildAsync(uri, listener).get(5, TimeUnit.SECONDS);
    }

    private static String message(String type, String senderId, String receiverId, String groupId, String content) {
        return "{\"messageId\":\"gateway-test\",\"type\":\"" + type
                + "\",\"senderId\":\"" + senderId + "\",\"senderName\":\"" + senderId
                + "\",\"receiverId\":" + jsonString(receiverId)
                + ",\"groupId\":" + jsonString(groupId)
                + ",\"content\":\"" + content
                + "\",\"timestamp\":\"2026-12-02T00:00:00Z\"}";
    }

    private static String jsonString(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    private static void broadcastBarrier(WebSocket sender, String senderId, MessageListener... listeners)
            throws Exception {
        String barrier = message("PUBLIC_MESSAGE", senderId, null, null, "registration barrier");
        sender.sendText(barrier, true).join();
        for (MessageListener listener : listeners) {
            assertEquals(barrier, listener.poll(3, TimeUnit.SECONDS));
        }
    }

    private void awaitTcpClientCount(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (tcpServer.getConnectedClientCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, tcpServer.getConnectedClientCount());
    }

    private static void awaitTcpPort(TcpMessagingServer server) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (server.getPort() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(server.getPort() > 0);
    }

    private static void closeWebSocket(WebSocket socket) throws Exception {
        if (socket != null && !socket.isOutputClosed()) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "test complete").get(2, TimeUnit.SECONDS);
        }
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    private static final class MessageListener implements WebSocket.Listener {
        private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder text = new StringBuilder();

        private String poll(long timeout, TimeUnit unit) throws InterruptedException {
            return messages.poll(timeout, unit);
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                messages.add(text.toString());
                text.setLength(0);
            }
            webSocket.request(1);
            return null;
        }
    }
}
