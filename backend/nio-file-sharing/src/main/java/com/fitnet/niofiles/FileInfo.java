package com.fitnet.niofiles;

/** A stored file: its name, size in bytes and lowercase hex SHA-256. */
public record FileInfo(String fileName, long size, String sha256) { }
