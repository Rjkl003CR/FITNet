# NIO File Sharing (Java NIO) – Member 05

Non-blocking file sharing server. **One thread** runs a `Selector` loop that
serves every upload and download at the same time. There is no thread per
client, and a slow or stalled client never holds up anyone else.

| Item | Value |
|---|---|
| Package | `com.fitnet.niofiles` |
| Port | TCP `5005` (`-Dnio.files.port`) |
| Storage | `<temp dir>/fitnet-nio-files` (`-Dnio.files.storage`) |
| Max file size | 500 MB (`-Dnio.files.max-bytes`) |
| Bind address | `127.0.0.1` (`-Dnio.files.bind=0.0.0.0` to share on the LAN) |

## Java NIO concepts used

| Concept | Where |
|---|---|
| `Selector`, `SelectionKey` (`OP_ACCEPT`, `OP_READ`, `OP_WRITE`) | `NioFileServer.runLoop()` multiplexes all connections on one thread |
| `ServerSocketChannel` (non-blocking) | `NioFileServer.start()` / `accept()` |
| `SocketChannel` (non-blocking) | Every client connection, on both server and client |
| `ByteBuffer` (heap + direct) | Request/response framing, plus one shared 64 KB direct buffer for upload data |
| `FileChannel.transferTo` (zero-copy) | Downloads on the server, uploads on the client |
| `FileChannel.write` | Uploads are written to a hidden `.part` file |
| `Files.move(ATOMIC_MOVE)` | A finished upload appears all at once, never half-written |
| Client `OP_CONNECT` + `finishConnect` | `NioFileClient` connects without blocking |

### How the server stays non-blocking

Each connection is a `TransferSession` that works through a fixed sequence of
states. On each readiness event it moves only the bytes the socket accepts
right now, records its progress (`position`, `remaining`) and returns to the
selector:

```
READ_HEADER --LIST/STATS------------------------> WRITE_RESPONSE --> DRAIN --> closed
READ_HEADER --UPLOAD--> RECEIVE_FILE -----------> WRITE_RESPONSE --> DRAIN --> closed
READ_HEADER --DOWNLOAD--> WRITE_RESPONSE --> STREAM_FILE ---------> DRAIN --> closed
```

* A partial header just waits for the next `OP_READ`.
* A full socket send buffer makes `transferTo` return 0. The session keeps its
  file position and waits for `OP_WRITE`.
* Each event handles at most 16 reads/writes per session, so a fast client
  cannot starve the others.
* Idle connections are closed after 30 s. A client that disconnects
  mid-upload is counted as failed and its `.part` file is deleted.

## Wire protocol

One request and one response per TCP connection. Integers are big-endian.

```
Request:  int32 magic 0x46534852 ("FSHR") | int8 version=1 | int8 op
  op 1 LIST
  op 2 UPLOAD    uint16 nameLen | name | int64 size | <size raw bytes>
  op 3 DOWNLOAD  uint16 nameLen | name
  op 4 STATS

Response: int8 status (0 OK, 1 ERROR)
  ERROR     int8 code (1 bad request, 2 not found, 3 too large, 4 busy, 5 internal) | uint16 len | message
  LIST      int32 count | count x (uint16 nameLen | name | int64 size | 32-byte SHA-256)
  UPLOAD    int64 size | 32-byte SHA-256
  DOWNLOAD  int64 size | 32-byte SHA-256 | <size raw bytes>
  STATS     4 x int32 + 6 x int64 counters | uint16 len | selector thread name
```

File names follow the same rule as the Gateway and TLS module: 1–255 safe
ASCII characters, starting with a letter or digit, with no path separators.
This blocks path traversal (`../secret`) and hidden files.

## Build and test

```powershell
cd backend
mvn -pl nio-file-sharing -am test
```

The 11 tests in `NioFileServerTest` cover:

- round trips with empty, small and 20 MB files
- 12 clients transferring at once, all on one selector thread
- **stalled clients**: one sends its header a byte at a time and another stops
  mid-upload, while a third client completes a 5 MB round trip
- path traversal, garbage requests and missing files
- the size limit, with no partial files left behind
- an aborted upload, which is cleaned up and counted as failed
- idle timeout
- indexing of existing files at startup
- stats reported over the protocol
- clean shutdown

## Run and demonstrate (2 minutes)

```powershell
cd backend
mvn -pl nio-file-sharing -am compile -q
```

**1. Concurrency demo.** It starts its own server, then 8 clients upload and
download 16 MB each at the same time:

```powershell
java -cp nio-file-sharing/target/classes com.fitnet.niofiles.NioFileSharingDemo 8 16
```

Expected output (the numbers vary):

```
  [server] active uploads=8 downloads=0 connections=8 (thread fitnet-nio-file-selector)
  [server] active uploads=0 downloads=8 connections=8 (thread fitnet-nio-file-selector)
=== Result ===
8 uploads + 8 downloads, 256 MB moved in 0.55 s (468 MB/s)
Every file passed its SHA-256 check.
Peak simultaneous transfers on the server: 8
Server I/O threads: 1 (fitnet-nio-file-selector) - no thread per client
```

**2. Standalone server and CLI client** (separate terminals):

```powershell
java -cp nio-file-sharing/target/classes com.fitnet.niofiles.NioFileServer
java -cp nio-file-sharing/target/classes com.fitnet.niofiles.NioFileClient upload C:\path\to\notes.pdf
java -cp nio-file-sharing/target/classes com.fitnet.niofiles.NioFileClient list
java -cp nio-file-sharing/target/classes com.fitnet.niofiles.NioFileClient download notes.pdf copy.pdf
java -cp nio-file-sharing/target/classes com.fitnet.niofiles.NioFileClient stats
```

To reach a server on another machine, put the host and port first:
`NioFileClient 192.168.1.20 5005 list`. Start that server with
`"-Dnio.files.bind=0.0.0.0"`.

**3. In the browser.** The Gateway embeds the NIO server on port 5005. Start
the Gateway (see the root README) and open
`http://localhost:3000/modules/nio-files`. Select several files and upload them
together. The **Active transfers** card shows them running at once, and
**Server I/O threads** stays at 1. To make the burst easy to see, run the demo
against the Gateway's server:

```powershell
java -cp nio-file-sharing/target/classes com.fitnet.niofiles.NioFileSharingDemo 8 64 127.0.0.1:5005
```

## Gateway API

| Method | Route | Description |
|---|---|---|
| `GET` | `/api/nio-files` | List files (`fileName`, `size`, `sha256`) |
| `POST` | `/api/nio-files` | Upload the raw request body; file name in the `X-Filename` header |
| `GET` | `/api/nio-files/download/{name}` | Download a file (`X-File-SHA256` header) |
| `GET` | `/api/nio-files/stats` | Live server counters |

Errors map to HTTP status codes: 400 bad request, 404 not found, 413 too large,
409 busy, 502 service unavailable. If port 5005 is already taken (for example
by a standalone `NioFileServer`), the Gateway uses that server instead. Set
`-Dnio.files.embedded=false` together with `-Dnio.files.host`/`-Dnio.files.port`
to always use an external server.

## How this differs from the other modules

* **TLS Secure Transfer (Member 04)** uses blocking `SSLSocket` streams for
  encrypted transfer.
* **TCP Messaging** uses an NIO selector for small chat frames.
* This module is about **moving large files concurrently**. It uses zero-copy
  `FileChannel.transferTo`, a shared direct buffer, and resumable partial
  writes, all on one thread.
