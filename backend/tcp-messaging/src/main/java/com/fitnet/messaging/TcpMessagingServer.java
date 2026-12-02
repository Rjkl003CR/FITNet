package com.fitnet.messaging;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Non-blocking Java NIO TCP messaging broker used by the Gateway.
 *
 * <p>Uses a single {@link Selector} event loop over {@link ServerSocketChannel}
 * and non-blocking {@link SocketChannel}s with {@link ByteBuffer} framing for
 * UTF-8, line-delimited JSON messages. Registered clients receive private
 * messages addressed to them and group messages for groups they joined; public
 * messages are broadcast to all connected clients.</p>
 */
public final class TcpMessagingServer implements AutoCloseable {
    public static final int DEFAULT_PORT = 6000;
    private static final int READ_BUFFER_SIZE = 8192;
    private static final int MAX_MESSAGE_BYTES = 64 * 1024;
    private static final String ID_PATTERN = "[A-Za-z0-9_.@-]{1,128}";

    private final int port;
    private final Object lifecycleLock = new Object();
    private final Set<ClientSession> clients = ConcurrentHashMap.newKeySet();
    private final Map<String, Set<ClientSession>> clientsByUser = new ConcurrentHashMap<>();
    private final Map<String, Set<ClientSession>> clientsByGroup = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile boolean running;
    private volatile int boundPort;
    private volatile Selector selector;
    private volatile ServerSocketChannel serverChannel;
    private volatile Thread selectorThread;
    private volatile CountDownLatch stoppedLatch;

    public TcpMessagingServer(int port) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Port must be between 0 and 65535.");
        }
        this.port = port;
    }

    public void start() throws IOException {
        synchronized (lifecycleLock) {
            if (running) {
                throw new IllegalStateException("TCP messaging server is already running.");
            }
            if (closed.get()) {
                throw new IllegalStateException("TCP messaging server is closed.");
            }
            Selector openedSelector = Selector.open();
            ServerSocketChannel openedServer = ServerSocketChannel.open();
            try {
                openedServer.configureBlocking(false);
                openedServer.bind(new InetSocketAddress(port));
                boundPort = ((InetSocketAddress) openedServer.getLocalAddress()).getPort();
                openedServer.register(openedSelector, SelectionKey.OP_ACCEPT);
            } catch (IOException error) {
                closeQuietly(openedServer);
                closeQuietly(openedSelector);
                throw error;
            }
            this.selector = openedSelector;
            this.serverChannel = openedServer;
            this.selectorThread = Thread.currentThread();
            this.stoppedLatch = new CountDownLatch(1);
            this.running = true;
        }

        System.out.println("FITNet TCP messaging NIO server listening on port " + boundPort);
        try {
            runEventLoop();
        } finally {
            running = false;
            cleanupResources();
            CountDownLatch latch = stoppedLatch;
            if (latch != null) {
                latch.countDown();
            }
        }
    }

    public int getPort() {
        int current = boundPort;
        return current != 0 ? current : port;
    }

    public int getConnectedClientCount() {
        clients.removeIf(client -> !client.isConnected());
        return clients.size();
    }

    @Override
    public void close() {
        closed.set(true);
        running = false;
        Selector activeSelector = selector;
        if (activeSelector != null) {
            activeSelector.wakeup();
        }
        CountDownLatch latch = stoppedLatch;
        if (latch != null && Thread.currentThread() != selectorThread) {
            try {
                latch.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        cleanupResources();
    }

    public static void main(String[] args) throws IOException {
        int port = Integer.getInteger("tcp.port", DEFAULT_PORT);
        TcpMessagingServer server = new TcpMessagingServer(port);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "tcp-nio-shutdown"));
        server.start();
    }

    void startUnchecked() {
        try {
            start();
        } catch (IOException error) {
            if (!closed.get()) {
                throw new IllegalStateException("TCP messaging server failed.", error);
            }
        }
    }

    private void runEventLoop() throws IOException {
        Selector activeSelector = selector;
        while (running && activeSelector != null && activeSelector.isOpen()) {
            activeSelector.select();
            if (!running) {
                break;
            }
            Iterator<SelectionKey> keys = activeSelector.selectedKeys().iterator();
            while (keys.hasNext()) {
                SelectionKey key = keys.next();
                keys.remove();
                if (!key.isValid()) {
                    continue;
                }
                if (key.isAcceptable()) {
                    acceptClients();
                } else {
                    if (key.isReadable()) {
                        readFromClient(key);
                    }
                    if (key.isValid() && key.isWritable()) {
                        writeToClient(key);
                    }
                }
            }
        }
    }

    private void acceptClients() {
        ServerSocketChannel server = serverChannel;
        Selector activeSelector = selector;
        if (server == null || activeSelector == null) {
            return;
        }
        while (running) {
            SocketChannel clientChannel = null;
            try {
                clientChannel = server.accept();
                if (clientChannel == null) {
                    break;
                }
                clientChannel.configureBlocking(false);
                ClientSession session = new ClientSession(clientChannel);
                SelectionKey key = clientChannel.register(activeSelector, SelectionKey.OP_READ, session);
                session.attachKey(key);
                clients.add(session);
            } catch (IOException error) {
                closeQuietly(clientChannel);
                if (running) {
                    System.err.println("TCP accept failed: " + error.getMessage());
                }
                break;
            }
        }
    }

    private void readFromClient(SelectionKey key) {
        ClientSession session = (ClientSession) key.attachment();
        if (session == null) {
            return;
        }
        session.readAndProcess();
    }

    private void writeToClient(SelectionKey key) {
        ClientSession session = (ClientSession) key.attachment();
        if (session == null) {
            return;
        }
        session.flushWrites();
    }

    private void broadcast(String message) {
        byte[] payload = (message + "\n").getBytes(StandardCharsets.UTF_8);
        for (ClientSession client : clients) {
            client.enqueue(ByteBuffer.wrap(payload));
        }
    }

    private void routePrivateMessage(String message, String senderId, String receiverId) {
        Set<ClientSession> recipients = ConcurrentHashMap.newKeySet();
        recipients.addAll(clientsByUser.getOrDefault(senderId, Set.of()));
        recipients.addAll(clientsByUser.getOrDefault(receiverId, Set.of()));
        deliver(message, recipients);
    }

    private void routeGroupMessage(String message, String groupId) {
        deliver(message, clientsByGroup.getOrDefault(groupId, Set.of()));
    }

    private void deliver(String message, Iterable<ClientSession> recipients) {
        byte[] payload = (message + "\n").getBytes(StandardCharsets.UTF_8);
        for (ClientSession client : recipients) {
            client.enqueue(ByteBuffer.wrap(payload));
        }
    }

    private void processMessage(ClientSession session, String line) {
        MessageJson.ParsedMessage message = MessageJson.parse(line);
        if (message == null) {
            return;
        }
        switch (message.type()) {
            case "REGISTER" -> session.register(message.userId());
            case "JOIN_GROUP" -> session.joinGroup(message.groupId());
            case "PRIVATE_MESSAGE" -> {
                if (session.isRegisteredAs(message.senderId())) {
                    routePrivateMessage(line, message.senderId(), message.receiverId());
                }
            }
            case "GROUP_MESSAGE" -> {
                if (session.isRegisteredAs(message.senderId())) {
                    session.joinGroup(message.groupId());
                    routeGroupMessage(line, message.groupId());
                }
            }
            case "PUBLIC_MESSAGE" -> {
                if (session.isRegisteredAs(message.senderId())) {
                    broadcast(line);
                }
            }
            default -> {
                // Invalid and unsupported frames are ignored.
            }
        }
    }

    private void cleanupResources() {
        synchronized (lifecycleLock) {
            for (ClientSession client : clients) {
                client.close();
            }
            clients.clear();
            closeQuietly(serverChannel);
            serverChannel = null;
            closeQuietly(selector);
            selector = null;
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Resource is already closing or closed.
        }
    }

    private final class ClientSession implements AutoCloseable {
        private final SocketChannel channel;
        private final ByteBuffer readBuffer = ByteBuffer.allocate(READ_BUFFER_SIZE);
        private final ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream();
        private final Queue<ByteBuffer> writeQueue = new ConcurrentLinkedQueue<>();
        private final Set<String> joinedGroups = ConcurrentHashMap.newKeySet();
        private SelectionKey key;
        private volatile String userId;

        private ClientSession(SocketChannel channel) {
            this.channel = channel;
        }

        private void attachKey(SelectionKey key) {
            this.key = key;
        }

        private void readAndProcess() {
            readBuffer.clear();
            int bytesRead;
            try {
                bytesRead = channel.read(readBuffer);
            } catch (IOException error) {
                if (running) {
                    System.err.println("TCP client disconnected: " + error.getMessage());
                }
                close();
                return;
            }

            if (bytesRead == -1) {
                close();
                return;
            }
            if (bytesRead == 0) {
                return;
            }

            readBuffer.flip();
            while (readBuffer.hasRemaining()) {
                byte b = readBuffer.get();
                if (b == '\n') {
                    String line = extractLine();
                    processMessage(this, line);
                } else {
                    if (lineBuffer.size() >= MAX_MESSAGE_BYTES) {
                        close();
                        return;
                    }
                    lineBuffer.write(b);
                }
            }
        }

        private String extractLine() {
            byte[] bytes = lineBuffer.toByteArray();
            lineBuffer.reset();
            int length = bytes.length;
            if (length > 0 && bytes[length - 1] == '\r') {
                length--;
            }
            return new String(bytes, 0, length, StandardCharsets.UTF_8);
        }

        private void enqueue(ByteBuffer buffer) {
            if (!isConnected()) {
                close();
                return;
            }
            writeQueue.add(buffer);
            flushWrites();
        }

        private void flushWrites() {
            while (!writeQueue.isEmpty()) {
                ByteBuffer head = writeQueue.peek();
                try {
                    channel.write(head);
                } catch (IOException error) {
                    close();
                    return;
                }
                if (head.hasRemaining()) {
                    setWriteInterest(true);
                    return;
                }
                writeQueue.poll();
            }
            setWriteInterest(false);
        }

        private void setWriteInterest(boolean enabled) {
            SelectionKey selectionKey = key;
            if (selectionKey == null || !selectionKey.isValid()) {
                return;
            }
            int currentOps = selectionKey.interestOps();
            int targetOps = enabled
                    ? (currentOps | SelectionKey.OP_WRITE)
                    : (currentOps & ~SelectionKey.OP_WRITE);
            if (currentOps != targetOps) {
                selectionKey.interestOps(targetOps);
            }
        }

        private boolean isConnected() {
            return channel.isConnected() && channel.isOpen();
        }

        private boolean register(String requestedUserId) {
            if (userId != null) {
                return userId.equals(requestedUserId);
            }
            userId = requestedUserId;
            clientsByUser.computeIfAbsent(requestedUserId, ignored -> ConcurrentHashMap.newKeySet()).add(this);
            return true;
        }

        private boolean isRegisteredAs(String requestedUserId) {
            return requestedUserId.equals(userId);
        }

        private void joinGroup(String groupId) {
            if (userId == null || !joinedGroups.add(groupId)) {
                return;
            }
            clientsByGroup.computeIfAbsent(groupId, ignored -> ConcurrentHashMap.newKeySet()).add(this);
        }

        @Override
        public void close() {
            clients.remove(this);
            String registeredUserId = userId;
            if (registeredUserId != null) {
                removeSession(clientsByUser, registeredUserId, this);
            }
            for (String groupId : joinedGroups) {
                removeSession(clientsByGroup, groupId, this);
            }
            joinedGroups.clear();
            writeQueue.clear();
            if (key != null) {
                key.cancel();
            }
            closeQuietly(channel);
        }
    }

    static final class MessageJson {
        private MessageJson() {}

        static ParsedMessage parse(String value) {
            if (value == null || value.length() > MAX_MESSAGE_BYTES) {
                return null;
            }

            try {
                Object parsed = new JsonParser(value).parseDocument();
                if (!(parsed instanceof Map<?, ?> object)) {
                    return null;
                }
                String type = stringValue(object.get("type"));
                if (type == null) {
                    return null;
                }
                if ("REGISTER".equals(type)) {
                    String userId = stringValue(object.get("userId"));
                    return isValidId(userId) ? new ParsedMessage(type, userId, null, null, null) : null;
                }
                if ("JOIN_GROUP".equals(type)) {
                    String groupId = stringValue(object.get("groupId"));
                    return isValidId(groupId) ? new ParsedMessage(type, null, null, null, groupId) : null;
                }
                if (!"PRIVATE_MESSAGE".equals(type)
                        && !"GROUP_MESSAGE".equals(type)
                        && !"PUBLIC_MESSAGE".equals(type)) {
                    return null;
                }

                String messageId = stringValue(object.get("messageId"));
                String senderId = stringValue(object.get("senderId"));
                String senderName = stringValue(object.get("senderName"));
                String content = stringValue(object.get("content"));
                String timestamp = stringValue(object.get("timestamp"));
                if (isBlank(messageId) || !isValidId(senderId) || isBlank(senderName)
                        || content == null || isBlank(timestamp)) {
                    return null;
                }

                Object receiverValue = object.get("receiverId");
                Object groupValue = object.get("groupId");
                if (receiverValue != null && !(receiverValue instanceof String)
                        || groupValue != null && !(groupValue instanceof String)) {
                    return null;
                }
                String receiverId = (String) receiverValue;
                String groupId = (String) groupValue;
                if ("PRIVATE_MESSAGE".equals(type) && !isValidId(receiverId)
                        || "GROUP_MESSAGE".equals(type) && !isValidId(groupId)) {
                    return null;
                }
                return new ParsedMessage(type, null, senderId, receiverId, groupId);
            } catch (IllegalArgumentException error) {
                return null;
            }
        }

        private static String stringValue(Object value) {
            return value instanceof String string ? string : null;
        }

        private static boolean isBlank(String value) {
            return value == null || value.isBlank();
        }

        private static boolean isValidId(String value) {
            return value != null && value.matches(ID_PATTERN);
        }

        record ParsedMessage(String type, String userId, String senderId, String receiverId, String groupId) {}

        private static final class JsonParser {
            private final String input;
            private int index;

            private JsonParser(String input) {
                this.input = input;
            }

            private Object parseDocument() {
                Object value = parseValue();
                skipWhitespace();
                if (index != input.length()) {
                    throw invalidJson();
                }
                return value;
            }

            private Object parseValue() {
                skipWhitespace();
                if (index >= input.length()) {
                    throw invalidJson();
                }
                return switch (input.charAt(index)) {
                    case '{' -> parseObject();
                    case '[' -> parseArray();
                    case '"' -> parseString();
                    case 't' -> parseLiteral("true", Boolean.TRUE);
                    case 'f' -> parseLiteral("false", Boolean.FALSE);
                    case 'n' -> parseLiteral("null", null);
                    default -> parseNumber();
                };
            }

            private Map<String, Object> parseObject() {
                index++;
                skipWhitespace();
                Map<String, Object> object = new HashMap<>();
                if (consume('}')) {
                    return object;
                }
                while (true) {
                    skipWhitespace();
                    if (index >= input.length() || input.charAt(index) != '"') {
                        throw invalidJson();
                    }
                    String key = parseString();
                    skipWhitespace();
                    require(':');
                    Object value = parseValue();
                    if (object.containsKey(key)) {
                        throw invalidJson();
                    }
                    object.put(key, value);
                    skipWhitespace();
                    if (consume('}')) {
                        return object;
                    }
                    require(',');
                }
            }

            private List<Object> parseArray() {
                index++;
                skipWhitespace();
                List<Object> array = new ArrayList<>();
                if (consume(']')) {
                    return array;
                }
                while (true) {
                    array.add(parseValue());
                    skipWhitespace();
                    if (consume(']')) {
                        return array;
                    }
                    require(',');
                }
            }

            private String parseString() {
                require('"');
                StringBuilder value = new StringBuilder();
                while (index < input.length()) {
                    char current = input.charAt(index++);
                    if (current == '"') {
                        return value.toString();
                    }
                    if (current < 0x20) {
                        throw invalidJson();
                    }
                    if (current != '\\') {
                        value.append(current);
                        continue;
                    }
                    if (index >= input.length()) {
                        throw invalidJson();
                    }
                    char escaped = input.charAt(index++);
                    switch (escaped) {
                        case '"', '\\', '/' -> value.append(escaped);
                        case 'b' -> value.append('\b');
                        case 'f' -> value.append('\f');
                        case 'n' -> value.append('\n');
                        case 'r' -> value.append('\r');
                        case 't' -> value.append('\t');
                        case 'u' -> value.append(parseUnicodeEscape());
                        default -> throw invalidJson();
                    }
                }
                throw invalidJson();
            }

            private char parseUnicodeEscape() {
                if (index + 4 > input.length()) {
                    throw invalidJson();
                }
                int value = 0;
                for (int count = 0; count < 4; count++) {
                    char current = input.charAt(index++);
                    int digit = current >= '0' && current <= '9' ? current - '0'
                            : current >= 'a' && current <= 'f' ? current - 'a' + 10
                            : current >= 'A' && current <= 'F' ? current - 'A' + 10 : -1;
                    if (digit < 0) {
                        throw invalidJson();
                    }
                    value = (value << 4) | digit;
                }
                return (char) value;
            }

            private Object parseNumber() {
                int start = index;
                consume('-');
                if (consume('0')) {
                    if (index < input.length() && Character.isDigit(input.charAt(index))) {
                        throw invalidJson();
                    }
                } else {
                    requireDigits();
                }
                if (consume('.')) {
                    requireDigits();
                }
                if (consume('e') || consume('E')) {
                    if (!consume('+')) {
                        consume('-');
                    }
                    requireDigits();
                }
                try {
                    return new BigDecimal(input.substring(start, index));
                } catch (NumberFormatException error) {
                    throw invalidJson();
                }
            }

            private void requireDigits() {
                int start = index;
                while (index < input.length() && input.charAt(index) >= '0' && input.charAt(index) <= '9') {
                    index++;
                }
                if (start == index) {
                    throw invalidJson();
                }
            }

            private Object parseLiteral(String literal, Object value) {
                if (!input.startsWith(literal, index)) {
                    throw invalidJson();
                }
                index += literal.length();
                return value;
            }

            private void skipWhitespace() {
                while (index < input.length()) {
                    char current = input.charAt(index);
                    if (current != ' ' && current != '\t' && current != '\r' && current != '\n') {
                        return;
                    }
                    index++;
                }
            }

            private boolean consume(char expected) {
                if (index < input.length() && input.charAt(index) == expected) {
                    index++;
                    return true;
                }
                return false;
            }

            private void require(char expected) {
                if (!consume(expected)) {
                    throw invalidJson();
                }
            }

            private IllegalArgumentException invalidJson() {
                return new IllegalArgumentException("Invalid JSON message.");
            }
        }
    }

    private static void removeSession(Map<String, Set<ClientSession>> registry, String key, ClientSession session) {
        Set<ClientSession> sessions = registry.get(key);
        if (sessions != null) {
            sessions.remove(session);
            if (sessions.isEmpty()) {
                registry.remove(key, sessions);
            }
        }
    }
}
