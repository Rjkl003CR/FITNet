package com.fitnet.niofiles;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * State machine for one client connection. Every method runs on the server's
 * single selector thread and never blocks on the network: each call moves as
 * many bytes as the socket accepts right now and then returns, leaving the
 * {@link SelectionKey} interest set describing what it is waiting for next.
 *
 * <pre>
 * READ_HEADER --LIST/STATS-------------------------&gt; WRITE_RESPONSE --&gt; DRAIN --&gt; closed
 * READ_HEADER --UPLOAD--&gt; RECEIVE_FILE ------------&gt; WRITE_RESPONSE --&gt; DRAIN --&gt; closed
 * READ_HEADER --DOWNLOAD--&gt; WRITE_RESPONSE --&gt; STREAM_FILE ----------&gt; DRAIN --&gt; closed
 * any error that can still be reported --------------&gt; WRITE_RESPONSE --&gt; DRAIN
 * </pre>
 */
final class TransferSession {
    enum State { READ_HEADER, RECEIVE_FILE, WRITE_RESPONSE, STREAM_FILE, DRAIN, CLOSED }

    private enum Role { NONE, UPLOAD, DOWNLOAD }

    /** Upper bound on reads/writes per readiness event so one fast client cannot starve the others. */
    private static final int MAX_IO_PER_EVENT = 16;
    private static final long DRAIN_MILLIS = 1_000;
    private static final long DRAIN_MAX_BYTES = 4L * 1024 * 1024;

    private final NioFileServer server;
    private final SocketChannel channel;
    private final SelectionKey key;
    private final ByteBuffer header = ByteBuffer.allocate(512);

    private State state = State.READ_HEADER;
    private State afterResponse = State.DRAIN;
    private Role role = Role.NONE;
    private ByteBuffer response;

    private String fileName;
    private FileChannel file;
    private Path tempFile;
    private MessageDigest digest;
    private long expectedSize;
    private long position;
    private long remaining;

    private long lastActivity = System.currentTimeMillis();
    private long drainDeadline;
    private long drained;

    TransferSession(NioFileServer server, SocketChannel channel, SelectionKey key) {
        this.server = server;
        this.channel = channel;
        this.key = key;
    }

    State state() { return state; }

    long lastActivity() { return lastActivity; }

    long drainDeadline() { return drainDeadline; }

    // ----------------------------------------------------------------- reads

    void onReadable() throws IOException {
        switch (state) {
            case READ_HEADER -> readHeader();
            case RECEIVE_FILE -> receiveFile();
            case DRAIN -> drain();
            default -> { }
        }
    }

    private void readHeader() throws IOException {
        int read = channel.read(header);
        if (read < 0) {
            close(); // client went away before finishing its request
            return;
        }
        if (read == 0) return;
        touch();
        FileProtocol.Request request;
        try {
            request = FileProtocol.tryParseRequest(header.duplicate().flip());
        } catch (NioFileException e) {
            respondError(e);
            return;
        }
        if (request == null) return; // need more bytes; wait for the next OP_READ
        try {
            switch (request.op()) {
                case FileProtocol.OP_LIST -> respond(listResponse(), State.DRAIN);
                case FileProtocol.OP_STATS -> respond(server.stats().snapshot().encode(), State.DRAIN);
                case FileProtocol.OP_DOWNLOAD -> startDownload(request);
                case FileProtocol.OP_UPLOAD -> startUpload(request);
                default -> throw new NioFileException(ErrorCode.BAD_REQUEST, "Unknown operation");
            }
        } catch (NioFileException e) {
            respondError(e);
        }
    }

    private void startUpload(FileProtocol.Request request) throws IOException {
        fileName = FileProtocol.requireSafeFileName(request.fileName());
        if (request.size() > server.maxFileBytes()) {
            throw new NioFileException(ErrorCode.TOO_LARGE, "File exceeds the configured size limit");
        }
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        expectedSize = request.size();
        remaining = request.size();
        tempFile = server.storage().resolve("." + UUID.randomUUID() + ".part");
        try {
            file = FileChannel.open(tempFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException e) {
            tempFile = null;
            throw new NioFileException(ErrorCode.INTERNAL, "Could not create the upload file");
        }
        role = Role.UPLOAD;
        server.stats().uploadStarted();
        state = State.RECEIVE_FILE;
        key.interestOps(SelectionKey.OP_READ);

        // The header read may already contain the first bytes of the file body.
        ByteBuffer leftover = header.duplicate().flip().position(request.headerBytes());
        if (leftover.remaining() > remaining) leftover.limit(leftover.position() + (int) remaining);
        if (leftover.hasRemaining()) consume(leftover);
        if (remaining == 0) finishUpload();
    }

    private void receiveFile() throws IOException {
        // One direct buffer is shared by every session: only this thread ever touches it.
        ByteBuffer buffer = server.ioBuffer();
        for (int i = 0; i < MAX_IO_PER_EVENT && remaining > 0 && state == State.RECEIVE_FILE; i++) {
            buffer.clear();
            if (buffer.capacity() > remaining) buffer.limit((int) remaining);
            int read = channel.read(buffer);
            if (read < 0) {
                close(); // disconnected mid-upload: counted as failed, temp file deleted
                return;
            }
            if (read == 0) break;
            touch();
            buffer.flip();
            consume(buffer);
        }
        if (remaining == 0) finishUpload();
    }

    /** Hashes and writes {@code data} to the upload file. */
    private void consume(ByteBuffer data) throws IOException {
        int length = data.remaining();
        digest.update(data.duplicate());
        try {
            while (data.hasRemaining()) file.write(data);
        } catch (IOException e) {
            respondError(new NioFileException(ErrorCode.INTERNAL, "Could not write the upload file"));
            return;
        }
        remaining -= length;
        server.stats().received(length);
    }

    private void finishUpload() throws IOException {
        if (state != State.RECEIVE_FILE) return; // an error response is already on its way
        file.close();
        file = null;
        Path target = server.storage().resolve(fileName);
        try {
            try {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            // On Windows a file that is being downloaded cannot be replaced.
            respondError(new NioFileException(ErrorCode.BUSY, "File is in use; try again later"));
            return;
        }
        tempFile = null;
        byte[] sha = digest.digest();
        server.index().put(fileName, new FileInfo(fileName, expectedSize, HexFormat.of().formatHex(sha)));
        endTransfer(true);
        ByteBuffer ok = ByteBuffer.allocate(1 + 8 + FileProtocol.SHA256_BYTES);
        ok.put(FileProtocol.STATUS_OK).putLong(expectedSize).put(sha);
        respond(ok.flip(), State.DRAIN);
    }

    private void startDownload(FileProtocol.Request request) throws IOException {
        fileName = FileProtocol.requireSafeFileName(request.fileName());
        FileInfo info = server.index().get(fileName);
        if (info == null) throw new NioFileException(ErrorCode.NOT_FOUND, "File not found");
        try {
            file = FileChannel.open(server.storage().resolve(fileName), StandardOpenOption.READ);
        } catch (NoSuchFileException e) {
            throw new NioFileException(ErrorCode.NOT_FOUND, "File not found");
        } catch (IOException e) {
            throw new NioFileException(ErrorCode.BUSY, "File is in use; try again later");
        }
        if (file.size() != info.size()) {
            throw new NioFileException(ErrorCode.INTERNAL, "Stored file changed on disk");
        }
        position = 0;
        remaining = info.size();
        role = Role.DOWNLOAD;
        server.stats().downloadStarted();
        ByteBuffer ok = ByteBuffer.allocate(1 + 8 + FileProtocol.SHA256_BYTES);
        ok.put(FileProtocol.STATUS_OK).putLong(info.size()).put(HexFormat.of().parseHex(info.sha256()));
        respond(ok.flip(), State.STREAM_FILE);
    }

    private void drain() throws IOException {
        ByteBuffer buffer = server.ioBuffer();
        for (int i = 0; i < MAX_IO_PER_EVENT; i++) {
            buffer.clear();
            int read = channel.read(buffer);
            if (read < 0) {
                close(); // the client closed its side: the normal end of a connection
                return;
            }
            drained += read;
            if (drained > DRAIN_MAX_BYTES) {
                close();
                return;
            }
            if (read == 0) return;
        }
    }

    // ---------------------------------------------------------------- writes

    void onWritable() throws IOException {
        switch (state) {
            case WRITE_RESPONSE -> writeResponse();
            case STREAM_FILE -> streamFile();
            default -> { }
        }
    }

    private void writeResponse() throws IOException {
        for (int i = 0; i < MAX_IO_PER_EVENT && response.hasRemaining(); i++) {
            if (channel.write(response) == 0) break;
            touch();
        }
        if (response.hasRemaining()) return; // socket buffer full; wait for the next OP_WRITE
        response = null;
        if (afterResponse == State.STREAM_FILE) {
            state = State.STREAM_FILE;
            streamFile();
        } else {
            startDrain();
        }
    }

    /** Sends the file with zero-copy {@link FileChannel#transferTo}, resuming at {@code position}. */
    private void streamFile() throws IOException {
        for (int i = 0; i < MAX_IO_PER_EVENT && remaining > 0; i++) {
            long sent = file.transferTo(position, Math.min(remaining, 1024L * 1024), channel);
            if (sent <= 0) break; // socket send buffer is full
            touch();
            position += sent;
            remaining -= sent;
            server.stats().sent(sent);
        }
        if (remaining > 0) return;
        file.close();
        file = null;
        endTransfer(true);
        startDrain();
    }

    // --------------------------------------------------------------- helpers

    private void respond(ByteBuffer body, State next) {
        response = body;
        afterResponse = next;
        state = State.WRITE_RESPONSE;
        key.interestOps(SelectionKey.OP_WRITE);
    }

    private void respondError(NioFileException error) throws IOException {
        endTransfer(false);
        closeFile();
        respond(FileProtocol.errorResponse(error.code(), error.getMessage()), State.DRAIN);
    }

    /**
     * Half-closes the connection after the response and discards anything the
     * client still sends, so closing never resets a response the client has
     * not read yet.
     */
    private void startDrain() throws IOException {
        state = State.DRAIN;
        drainDeadline = System.currentTimeMillis() + DRAIN_MILLIS;
        channel.shutdownOutput();
        key.interestOps(SelectionKey.OP_READ);
    }

    private void endTransfer(boolean success) {
        if (role == Role.UPLOAD) server.stats().uploadFinished(success);
        if (role == Role.DOWNLOAD) server.stats().downloadFinished(success);
        role = Role.NONE;
    }

    private void closeFile() {
        if (file != null) {
            try { file.close(); } catch (IOException ignored) { }
            file = null;
        }
        if (tempFile != null) {
            try { Files.deleteIfExists(tempFile); } catch (IOException ignored) { }
            tempFile = null;
        }
    }

    private ByteBuffer listResponse() {
        List<FileInfo> files = server.index().values().stream()
                .sorted(java.util.Comparator.comparing(FileInfo::fileName)).toList();
        int size = 1 + 4;
        for (FileInfo info : files) size += 2 + info.fileName().length() + 8 + FileProtocol.SHA256_BYTES;
        ByteBuffer buffer = ByteBuffer.allocate(size);
        buffer.put(FileProtocol.STATUS_OK).putInt(files.size());
        for (FileInfo info : files) {
            FileProtocol.putString(buffer, info.fileName().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            buffer.putLong(info.size()).put(HexFormat.of().parseHex(info.sha256()));
        }
        return buffer.flip();
    }

    private void touch() {
        lastActivity = System.currentTimeMillis();
    }

    /** Releases everything; an unfinished transfer is counted as failed. */
    void close() {
        if (state == State.CLOSED) return;
        state = State.CLOSED;
        endTransfer(false);
        closeFile();
        key.cancel();
        try { channel.close(); } catch (IOException ignored) { }
        server.sessionClosed(this);
    }
}
