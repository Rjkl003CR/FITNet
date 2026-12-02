# TCP Messaging (Java NIO)

The TCP messaging broker accepts UTF-8, line-delimited JSON messages on port
`6000` (configurable via `-Dtcp.port`). Clients register a `userId` after
connecting, and may join groups using `groupId`. The broker routes
`PRIVATE_MESSAGE` frames to the sender and connected recipient, routes
`GROUP_MESSAGE` frames to joined group members, and broadcasts `PUBLIC_MESSAGE`
frames to all connected clients. `SYSTEM` frames are not routed. Browser clients connect to the
Gateway WebSocket, not to the raw TCP socket.

The TCP and Gateway modules must use the same `tcp.port` system property when
overriding the default. Registered IDs must contain 1-128 letters, digits,
periods, underscores, `@`, or hyphens.

## Java NIO Implementation

- **`TcpMessagingServer`**: Non-blocking event-loop broker using
  `ServerSocketChannel`, `Selector` (`OP_ACCEPT`, `OP_READ`, `OP_WRITE`),
  `SelectionKey`, non-blocking `SocketChannel`s, and `ByteBuffer` framing with
  per-client read/write buffers so partial reads and partial writes never block
  the selector thread.
- **`TcpMessagingClient`**: Non-blocking NIO client using `SocketChannel`
  (`OP_CONNECT`, `OP_READ`, `OP_WRITE`), `Selector`, and `ByteBuffer`s to send
  and receive newline-delimited UTF-8 JSON frames.

## Build and Test

From `C:\FITNet\FITNet\backend`:

```powershell
mvn -pl tcp-messaging -am clean test
mvn clean test
```

## Run and Demonstrate

1. Start the NIO TCP Messaging server:

```powershell
cd C:\FITNet\FITNet\backend
mvn -pl tcp-messaging -am compile
java -cp tcp-messaging\target\classes com.fitnet.messaging.TcpMessagingServer
```

Use `"-Dtcp.port=6000"` in PowerShell (or `-Dtcp.port=6000` in bash) to choose a custom port.

2. Connect multiple NIO clients in separate terminals (e.g., 3 clients):

```powershell
java -cp tcp-messaging\target\classes com.fitnet.messaging.TcpMessagingClient student-1
java -cp tcp-messaging\target\classes com.fitnet.messaging.TcpMessagingClient student-2
java -cp tcp-messaging\target\classes com.fitnet.messaging.TcpMessagingClient student-3
```

Type any text (or raw FITNet JSON) in any client terminal and press Enter; the
NIO `Selector` server broadcasts the validated JSON message to all connected
clients in real time.

3. Optional full-stack integration with Gateway and Frontend:

```powershell
# Terminal 1: TCP NIO broker (default port 6000)
java -cp tcp-messaging\target\classes com.fitnet.messaging.TcpMessagingServer

# Terminal 2: Java Gateway (HTTP 8080, WebSocket bridge 8081 -> TCP 6000)
mvn -pl gateway -am compile
java -cp "gateway\target\classes;tcp-messaging\target\classes;secure-transfer\target\classes" com.fitnet.gateway.GatewayServer
```

For direct Java integration:

```java
try (TcpMessagingClient client =
             new TcpMessagingClient("127.0.0.1", 6000, System.out::println)) {
    client.register("u1");
    client.joinGroup("net-lab");
    client.send("{\"messageId\":\"m1\",\"type\":\"PRIVATE_MESSAGE\","
            + "\"senderId\":\"u1\",\"senderName\":\"Alex\","
            + "\"receiverId\":\"u2\",\"groupId\":null,"
            + "\"content\":\"Hello\",\"timestamp\":\"2026-11-28T10:00:00Z\"}");
}
```

## Executor-Based Multithreading Demonstration

The `com.fitnet.messaging.concurrent` package is a separate blocking-I/O
implementation used to demonstrate managed multithreading. It does not replace
the NIO broker above. Its accept thread delegates each connected socket to a
fixed `ExecutorService`, while a `ConcurrentHashMap` protects the registered
client state and each client has a synchronized writer.

### Build and test

Requirements:

- JDK 21 or newer
- Maven 3.9 or newer

From the `backend` directory:

```bash
mvn -pl tcp-messaging -am test
```

The concurrency suite verifies simultaneous senders, abrupt disconnects,
duplicate usernames, pool saturation, protocol errors, and graceful shutdown.

### Start the multithreaded server

```bash
mvn -pl tcp-messaging -am compile
java -cp tcp-messaging/target/classes \
  com.fitnet.messaging.concurrent.ConcurrentMessagingServer
```

The server listens on port `6001` by default with 20 worker threads. Override these
values with JVM system properties:

```bash
java -Dconcurrent.port=7001 -Dconcurrent.pool.size=5 \
  -cp tcp-messaging/target/classes \
  com.fitnet.messaging.concurrent.ConcurrentMessagingServer
```

On Windows PowerShell, replace `/` in the classpath with `\` and enter the
command on one line.

### Line protocol

Every connection sends UTF-8 commands separated by newlines. The first command
must register a unique username.

| Client command | Server response or behavior |
|---|---|
| `JOIN|alice` | Registers `alice`; the connection remains open. |
| `CHAT|Hello` | Broadcasts `CHAT|alice|Hello` to every registered client. |
| `QUIT` | Unregisters and closes that client connection. |
| Invalid command | Returns an `ERROR|...` line only to its sender. |

Usernames are 1-32 characters and may contain letters, digits, `_`, `-`, and
`.`. Commands longer than 8,192 characters are rejected. During graceful
shutdown, registered clients receive `SERVER|SHUTDOWN`.

### Five-client evaluation demo

Start the server, then open five terminals and connect each one with Netcat:

```bash
nc 127.0.0.1 6001
```

In the five terminals, enter one unique join command per client:

```text
JOIN|student1
JOIN|student2
JOIN|student3
JOIN|student4
JOIN|student5
```

Enter `CHAT|Hello campus` in any client. All five terminals should display:

```text
CHAT|student1|Hello campus
```

Close one terminal abruptly, then send another chat from a remaining client to
show that other worker threads continue normally. Stop the server with
`Ctrl+C`; connected clients receive the shutdown notification.

### Two-minute explanation

1. The main thread blocks only in `ServerSocket.accept()`.
2. Every accepted socket is submitted to a fixed `ExecutorService`.
3. `ConcurrentHashMap.putIfAbsent()` makes username registration atomic.
4. Per-client synchronized writers prevent simultaneous broadcasts from
   interleaving bytes.
5. `finally` unregisters disconnected clients, while `close()` shuts down the
   socket and executor resources.
