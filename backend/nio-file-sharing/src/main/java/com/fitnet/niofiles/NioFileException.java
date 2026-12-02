package com.fitnet.niofiles;

import java.io.IOException;

/** A request the file server rejected, carrying the protocol error code. */
public final class NioFileException extends IOException {
    private final ErrorCode code;

    public NioFileException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
