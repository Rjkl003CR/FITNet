package com.fitnet.niofiles;

/** Error categories sent in protocol error responses. */
public enum ErrorCode {
    BAD_REQUEST(1),
    NOT_FOUND(2),
    TOO_LARGE(3),
    BUSY(4),
    INTERNAL(5);

    private final byte wireValue;

    ErrorCode(int wireValue) {
        this.wireValue = (byte) wireValue;
    }

    public byte wireValue() {
        return wireValue;
    }

    public static ErrorCode fromWire(byte value) {
        for (ErrorCode code : values()) {
            if (code.wireValue == value) return code;
        }
        return INTERNAL;
    }
}
