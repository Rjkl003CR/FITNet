package com.fitnet.niofiles;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Binary wire protocol shared by {@link NioFileServer} and {@link NioFileClient}.
 *
 * <p>Each TCP connection carries exactly one request and one response. All
 * integers are big-endian ({@link ByteBuffer}'s default order).</p>
 *
 * <pre>
 * Request header
 *   int32  magic    0x46534852 ("FSHR")
 *   int8   version  1
 *   int8   op       LIST=1 | UPLOAD=2 | DOWNLOAD=3 | STATS=4
 *   UPLOAD:   uint16 nameLength, name (UTF-8), int64 size, then size raw bytes
 *   DOWNLOAD: uint16 nameLength, name (UTF-8)
 *
 * Response
 *   int8 status     OK=0 | ERROR=1
 *   ERROR:    int8 errorCode, uint16 messageLength, message (UTF-8)
 *   LIST:     int32 count, count x (uint16 nameLength, name, int64 size, 32-byte SHA-256)
 *   UPLOAD:   int64 size, 32-byte SHA-256
 *   DOWNLOAD: int64 size, 32-byte SHA-256, then size raw bytes
 *   STATS:    see {@link TransferStats.Snapshot}
 * </pre>
 */
public final class FileProtocol {
    public static final int MAGIC = 0x46534852;
    public static final byte VERSION = 1;

    public static final byte OP_LIST = 1;
    public static final byte OP_UPLOAD = 2;
    public static final byte OP_DOWNLOAD = 3;
    public static final byte OP_STATS = 4;

    public static final byte STATUS_OK = 0;
    public static final byte STATUS_ERROR = 1;

    /** Fixed prefix: magic + version + op. */
    public static final int PREFIX_BYTES = 6;
    public static final int MAX_NAME_BYTES = 255;
    public static final int SHA256_BYTES = 32;
    /** Largest possible request header: prefix + name length + name + size. */
    public static final int MAX_HEADER_BYTES = PREFIX_BYTES + 2 + MAX_NAME_BYTES + 8;
    /** Size of the direct buffers used to move file data. */
    public static final int CHUNK_BYTES = 64 * 1024;

    public static final int DEFAULT_PORT = 5005;

    private static final Pattern SAFE_NAME =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._ ()\\[\\],&'-]{0,254}");

    private FileProtocol() { }

    /** Same naming rule as the Gateway and the TLS transfer module: no paths, no hidden files. */
    public static boolean isSafeFileName(String name) {
        return name != null && SAFE_NAME.matcher(name).matches()
                && !name.endsWith(".") && !name.endsWith(" ");
    }

    public static String requireSafeFileName(String name) throws NioFileException {
        if (!isSafeFileName(name)) {
            throw new NioFileException(ErrorCode.BAD_REQUEST,
                    "File name must be 1-255 safe ASCII characters without path separators");
        }
        return name;
    }

    /** Builds a complete request header ready to be written to a channel. */
    public static ByteBuffer request(byte op, String fileName, long size) {
        byte[] name = fileName == null ? new byte[0] : fileName.getBytes(StandardCharsets.UTF_8);
        boolean hasName = op == OP_UPLOAD || op == OP_DOWNLOAD;
        ByteBuffer buffer = ByteBuffer.allocate(PREFIX_BYTES + (hasName ? 2 + name.length : 0)
                + (op == OP_UPLOAD ? 8 : 0));
        buffer.putInt(MAGIC).put(VERSION).put(op);
        if (hasName) putString(buffer, name);
        if (op == OP_UPLOAD) buffer.putLong(size);
        return buffer.flip();
    }

    static void putString(ByteBuffer buffer, byte[] utf8) {
        buffer.putShort((short) utf8.length).put(utf8);
    }

    static String getString(ByteBuffer buffer) {
        byte[] bytes = new byte[Short.toUnsignedInt(buffer.getShort())];
        buffer.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static ByteBuffer errorResponse(ErrorCode code, String message) {
        byte[] text = message.getBytes(StandardCharsets.UTF_8);
        if (text.length > 1024) text = java.util.Arrays.copyOf(text, 1024);
        ByteBuffer buffer = ByteBuffer.allocate(1 + 1 + 2 + text.length);
        buffer.put(STATUS_ERROR).put(code.wireValue());
        putString(buffer, text);
        return buffer.flip();
    }

    /** A parsed request header. {@code headerBytes} is where file data starts for uploads. */
    record Request(byte op, String fileName, long size, int headerBytes) { }

    /**
     * Tries to parse a request header from {@code data} (in read mode) without
     * consuming it. Returns {@code null} when more bytes are needed.
     */
    static Request tryParseRequest(ByteBuffer data) throws NioFileException {
        ByteBuffer view = data.duplicate();
        if (view.remaining() < PREFIX_BYTES) return null;
        if (view.getInt() != MAGIC) throw new NioFileException(ErrorCode.BAD_REQUEST, "Not a FITNet NIO file request");
        byte version = view.get();
        if (version != VERSION) {
            throw new NioFileException(ErrorCode.BAD_REQUEST, "Unsupported protocol version " + version);
        }
        byte op = view.get();
        switch (op) {
            case OP_LIST, OP_STATS -> {
                return new Request(op, null, 0, PREFIX_BYTES);
            }
            case OP_UPLOAD, OP_DOWNLOAD -> {
                if (view.remaining() < 2) return null;
                int nameLength = Short.toUnsignedInt(view.getShort());
                if (nameLength == 0 || nameLength > MAX_NAME_BYTES) {
                    throw new NioFileException(ErrorCode.BAD_REQUEST, "Invalid file name length");
                }
                int sizeBytes = op == OP_UPLOAD ? 8 : 0;
                if (view.remaining() < nameLength + sizeBytes) return null;
                byte[] name = new byte[nameLength];
                view.get(name);
                long size = op == OP_UPLOAD ? view.getLong() : 0;
                if (size < 0) throw new NioFileException(ErrorCode.BAD_REQUEST, "Negative file size");
                return new Request(op, new String(name, StandardCharsets.UTF_8), size,
                        PREFIX_BYTES + 2 + nameLength + sizeBytes);
            }
            default -> throw new NioFileException(ErrorCode.BAD_REQUEST, "Unknown operation " + op);
        }
    }
}
