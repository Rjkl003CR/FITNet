package com.fitnet.niofiles;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Non-blocking client for {@link NioFileServer}. Each operation opens its own
 * {@link SocketChannel} in non-blocking mode and waits for readiness with a
 * {@link Selector}; the timeout applies to every wait, so a transfer that
 * keeps making progress never times out. Instances are thread-safe because
 * they hold no connection state.
 */
public final class NioFileClient {
    private final String host;
    private final int port;
    private final long timeoutMillis;

    public NioFileClient(String host, int port) {
        this(host, port, Duration.ofSeconds(30));
    }

    public NioFileClient(String host, int port, Duration timeout) {
        this.host = host;
        this.port = port;
        this.timeoutMillis = Math.max(1, timeout.toMillis());
    }

    public List<FileInfo> list() throws IOException {
        try (Connection connection = new Connection()) {
            connection.writeFully(FileProtocol.request(FileProtocol.OP_LIST, null, 0));
            connection.readStatus();
            int count = connection.read(4).getInt();
            List<FileInfo> files = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String name = connection.readString();
                ByteBuffer rest = connection.read(8 + FileProtocol.SHA256_BYTES);
                long size = rest.getLong();
                byte[] sha = new byte[FileProtocol.SHA256_BYTES];
                rest.get(sha);
                files.add(new FileInfo(name, size, HexFormat.of().formatHex(sha)));
            }
            return files;
        }
    }

    /** Uploads {@code source} as {@code fileName}, sending the file with zero-copy {@code transferTo}. */
    public FileInfo upload(Path source, String fileName) throws IOException {
        FileProtocol.requireSafeFileName(fileName);
        try (FileChannel file = FileChannel.open(source, StandardOpenOption.READ);
             Connection connection = new Connection()) {
            long size = file.size();
            connection.writeFully(FileProtocol.request(FileProtocol.OP_UPLOAD, fileName, size));
            long position = 0;
            while (position < size) {
                int ready = connection.await(SelectionKey.OP_WRITE | SelectionKey.OP_READ);
                if ((ready & SelectionKey.OP_READ) != 0) break; // server answered early: an error
                position += file.transferTo(position, Math.min(size - position, 1024L * 1024), connection.channel);
            }
            connection.readStatus();
            return connection.readFileInfo(fileName);
        }
    }

    /** Downloads {@code fileName} to {@code target}, verifying its SHA-256 before the file appears. */
    public FileInfo download(String fileName, Path target) throws IOException {
        FileProtocol.requireSafeFileName(fileName);
        MessageDigest digest = sha256();
        Path temporary = target.resolveSibling(target.getFileName() + ".part");
        try (Connection connection = new Connection()) {
            connection.writeFully(FileProtocol.request(FileProtocol.OP_DOWNLOAD, fileName, 0));
            connection.readStatus();
            FileInfo info = connection.readFileInfo(fileName);
            try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.allocateDirect(FileProtocol.CHUNK_BYTES);
                long remaining = info.size();
                while (remaining > 0) {
                    buffer.clear();
                    if (buffer.capacity() > remaining) buffer.limit((int) remaining);
                    int read = connection.readSome(buffer);
                    buffer.flip();
                    digest.update(buffer.duplicate());
                    while (buffer.hasRemaining()) out.write(buffer);
                    remaining -= read;
                }
            }
            String actual = HexFormat.of().formatHex(digest.digest());
            if (!actual.equals(info.sha256())) throw new IOException("Downloaded file failed the SHA-256 check");
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            return info;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public TransferStats.Snapshot stats() throws IOException {
        try (Connection connection = new Connection()) {
            connection.writeFully(FileProtocol.request(FileProtocol.OP_STATS, null, 0));
            connection.readStatus();
            ByteBuffer fixed = connection.read(TransferStats.Snapshot.FIXED_BYTES);
            return TransferStats.Snapshot.decode(fixed, connection.readString());
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One non-blocking connection plus the selector used to wait on it. */
    private final class Connection implements Closeable {
        private final Selector selector;
        private final SocketChannel channel;
        private final SelectionKey key;

        Connection() throws IOException {
            selector = Selector.open();
            SocketChannel opened = null;
            try {
                opened = SocketChannel.open();
                opened.configureBlocking(false);
                boolean connected = opened.connect(new InetSocketAddress(host, port));
                channel = opened;
                key = channel.register(selector, 0);
                while (!connected) {
                    await(SelectionKey.OP_CONNECT);
                    connected = channel.finishConnect();
                }
            } catch (IOException | RuntimeException e) {
                if (opened != null) opened.close();
                selector.close();
                throw e;
            }
        }

        /** Waits until the channel is ready for any of {@code ops}; returns the ready set. */
        int await(int ops) throws IOException {
            key.interestOps(ops);
            if (selector.select(timeoutMillis) == 0) {
                throw new SocketTimeoutException("NIO file server did not respond within " + timeoutMillis + " ms");
            }
            selector.selectedKeys().clear();
            return key.readyOps();
        }

        void writeFully(ByteBuffer buffer) throws IOException {
            while (buffer.hasRemaining()) {
                if (channel.write(buffer) == 0) await(SelectionKey.OP_WRITE);
            }
        }

        /** Reads at least one byte. */
        int readSome(ByteBuffer buffer) throws IOException {
            while (true) {
                int read = channel.read(buffer);
                if (read < 0) throw new EOFException("NIO file server closed the connection");
                if (read > 0) return read;
                await(SelectionKey.OP_READ);
            }
        }

        ByteBuffer read(int length) throws IOException {
            ByteBuffer buffer = ByteBuffer.allocate(length);
            while (buffer.hasRemaining()) readSome(buffer);
            return buffer.flip();
        }

        String readString() throws IOException {
            byte[] bytes = new byte[Short.toUnsignedInt(read(2).getShort())];
            read(bytes.length).get(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }

        /** Reads the status byte and throws the server's error, if any. */
        void readStatus() throws IOException {
            byte status = read(1).get();
            if (status == FileProtocol.STATUS_OK) return;
            if (status != FileProtocol.STATUS_ERROR) throw new IOException("Invalid response status " + status);
            ErrorCode code = ErrorCode.fromWire(read(1).get());
            throw new NioFileException(code, readString());
        }

        FileInfo readFileInfo(String fileName) throws IOException {
            ByteBuffer body = read(8 + FileProtocol.SHA256_BYTES);
            long size = body.getLong();
            byte[] sha = new byte[FileProtocol.SHA256_BYTES];
            body.get(sha);
            return new FileInfo(fileName, size, HexFormat.of().formatHex(sha));
        }

        @Override
        public void close() throws IOException {
            try {
                channel.close();
            } finally {
                selector.close();
            }
        }
    }

    /**
     * Command line client. Usage:
     * {@code NioFileClient [host] [port] list | stats | upload <file> [name] | download <name> <target>}
     */
    public static void main(String[] args) throws Exception {
        int index = 0;
        String host = "127.0.0.1";
        int port = FileProtocol.DEFAULT_PORT;
        if (args.length > index + 1 && !isCommand(args[index])) {
            host = args[index++];
            port = Integer.parseInt(args[index++]);
        }
        if (args.length <= index) {
            System.err.println("Usage: NioFileClient [host port] list | stats | upload <file> [name] | download <name> <target>");
            System.exit(2);
        }
        NioFileClient client = new NioFileClient(host, port);
        String command = args[index++];
        switch (command) {
            case "list" -> {
                List<FileInfo> files = client.list();
                if (files.isEmpty()) System.out.println("(no files)");
                files.forEach(f -> System.out.printf("%-40s %12d bytes  %s%n", f.fileName(), f.size(), f.sha256()));
            }
            case "stats" -> System.out.println(client.stats());
            case "upload" -> {
                Path source = Path.of(args[index++]);
                String name = args.length > index ? args[index] : source.getFileName().toString();
                long start = System.nanoTime();
                FileInfo info = client.upload(source, name);
                System.out.printf("Uploaded %s (%d bytes, sha256 %s) in %d ms%n", info.fileName(), info.size(),
                        info.sha256(), (System.nanoTime() - start) / 1_000_000);
            }
            case "download" -> {
                String name = args[index++];
                Path target = Path.of(args.length > index ? args[index] : name);
                long start = System.nanoTime();
                FileInfo info = client.download(name, target);
                System.out.printf("Downloaded %s to %s (%d bytes, SHA-256 verified) in %d ms%n", info.fileName(),
                        target.toAbsolutePath(), info.size(), (System.nanoTime() - start) / 1_000_000);
            }
            default -> {
                System.err.println("Unknown command: " + command);
                System.exit(2);
            }
        }
    }

    private static boolean isCommand(String value) {
        return switch (value) {
            case "list", "stats", "upload", "download" -> true;
            default -> false;
        };
    }
}
