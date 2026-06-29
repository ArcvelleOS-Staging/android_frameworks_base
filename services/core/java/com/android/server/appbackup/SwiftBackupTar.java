/*
 * Copyright (C) 2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.appbackup;

import static com.android.server.appbackup.ArchiveChecks.require;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Converts Swift's package-rooted tar streams to the tar subset supported by installd. */
final class SwiftBackupTar {
    private static final long MAX_FILE_BYTES = ArchiveChecks.MAX_BYTES;
    private static final int MAX_ENTRIES = 100000;
    private static final int MAX_PATH_BYTES = 4095;

    private SwiftBackupTar() {}

    private static void validate(TarArchiveEntry entry) throws IOException {
        require(entry.isCheckSumOK(), "Swift tar checksum mismatch");
        require(!entry.isSparse() && (entry.isFile() || entry.isDirectory())
                && !entry.isSymbolicLink() && !entry.isLink(),
                "Swift backup contains a link or special file that App Backup cannot restore");
        require(entry.getSize() >= 0 && entry.getSize() <= MAX_FILE_BYTES
                && (!entry.isDirectory() || entry.getSize() == 0),
                "Swift backup contains an invalid or oversized file");
    }

    static String safePath(String name) throws IOException {
        require(!name.isEmpty() && !name.startsWith("/") && name.indexOf('\\') < 0
                && name.indexOf('\0') < 0, "Unsafe path in Swift backup");
        while (name.startsWith("./")) name = name.substring(2);
        while (name.endsWith("/")) name = name.substring(0, name.length() - 1);
        require(!name.isEmpty(), "Empty path in Swift backup");
        for (String part : name.split("/", -1)) {
            require(!part.isEmpty() && !part.matches("\\.+"), "Unsafe path in Swift backup");
        }
        return name;
    }

    private static void checkRestorePath(String name) throws IOException {
        final String path = safePath(name);
        require(name.getBytes(StandardCharsets.UTF_8).length <= MAX_PATH_BYTES,
                "App-data path exceeds the filesystem limit");
        for (String part : path.split("/")) {
            require(part.getBytes(StandardCharsets.UTF_8).length <= 255,
                    "App-data filename exceeds the filesystem limit");
        }
    }

    static void checkRestoreLimits(File file) throws IOException {
        require(checkTar(file, false) <= MAX_ENTRIES, "Too many app-data entries for App Backup");
    }

    private static int checkTar(File file, boolean allowMetadata) throws IOException {
        require(file.length() >= 1024 && file.length() % 512 == 0
                && file.length() <= ArchiveChecks.MAX_BYTES, "Truncated or oversized Swift tar");
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            final byte[] header = new byte[512];
            int count = 0, recordCount = 0, consecutiveMetadata = 0;
            long metadataBytes = 0, globalMetadataBytes = 0;
            Long globalPaxSize = null, localPaxSize = null;
            String longName = null;
            while (in.getFilePointer() < in.length()) {
                in.readFully(header);
                boolean zero = true;
                for (byte b : header) if (b != 0) { zero = false; break; }
                if (zero) {
                    require(in.length() - in.getFilePointer() >= 512, "Missing Swift tar terminator");
                    while (in.getFilePointer() < in.length()) {
                        in.readFully(header);
                        for (byte b : header) require(b == 0, "Unexpected bytes after Swift tar end");
                    }
                    require(consecutiveMetadata == 0, "Swift tar metadata has no file entry");
                    return count;
                }
                require(++recordCount <= MAX_ENTRIES * 3, "Too many Swift tar records");
                require((header[124] & 0x80) == 0 || (header[124] & 0xff) == 0x80,
                        "Negative or overflowing Swift tar size");
                final TarArchiveEntry entry = new TarArchiveEntry(header);
                require(entry.isCheckSumOK(), "Swift tar checksum mismatch");
                final long dataOffset = in.getFilePointer();
                final boolean metadata = entry.isPaxHeader() || entry.isGlobalPaxHeader()
                        || entry.isGNULongNameEntry();
                if (metadata) {
                    if (!allowMetadata) {
                        require(entry.isGNULongNameEntry() && consecutiveMetadata == 0,
                                "App Backup requires converted tar metadata");
                        require(entry.getSize() > 1 && entry.getSize() <= MAX_PATH_BYTES + 1,
                                "Invalid app-data long-name size");
                        final byte[] bytes = new byte[(int) entry.getSize()];
                        in.readFully(bytes);
                        require(bytes[bytes.length - 1] == 0,
                                "Unterminated app-data long name");
                        longName = StandardCharsets.UTF_8.newDecoder()
                                .decode(ByteBuffer.wrap(bytes, 0, bytes.length - 1)).toString();
                        checkRestorePath(longName);
                    }
                    metadataBytes += entry.getSize();
                    if (entry.isGlobalPaxHeader()) globalMetadataBytes += entry.getSize();
                    require(entry.getSize() >= 0 && metadataBytes <= (1 << 20)
                            && globalMetadataBytes <= (1 << 20)
                            && ++consecutiveMetadata <= 8, "Swift tar metadata is too large");
                    if (entry.isPaxHeader() || entry.isGlobalPaxHeader()) {
                        final byte[] records = new byte[(int) entry.getSize()];
                        in.readFully(records);
                        if (entry.isGlobalPaxHeader()) {
                            globalPaxSize = paxSize(records, globalPaxSize);
                        } else {
                            localPaxSize = paxSize(records, localPaxSize);
                        }
                    }
                } else {
                    ++count;
                    require(header[156] == 0 || header[156] == '0' || header[156] == '5',
                            "Swift backup contains an unsupported tar record");
                    safePath(entry.getName());
                    if (!allowMetadata) {
                        checkRestorePath(longName != null ? longName : entry.getName());
                    }
                    longName = null;
                    final Long size = localPaxSize != null ? localPaxSize : globalPaxSize;
                    if (size != null && size >= 0) entry.setSize(size);
                    validate(entry);
                    localPaxSize = null;
                    consecutiveMetadata = 0;
                    metadataBytes = 0;
                }
                final long size = entry.getSize();
                final long padded = size + (512 - size % 512) % 512;
                require(padded <= in.length() - dataOffset - 1024,
                        "Truncated Swift tar entry");
                in.seek(dataOffset + padded);
            }
            throw new IOException("Missing Swift tar terminator");
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid Swift tar header", e);
        }
    }

    private static Long paxSize(byte[] records, Long previous) throws IOException {
        int offset = 0;
        while (offset < records.length) {
            final int start = offset;
            int length = 0;
            while (offset < records.length && records[offset] >= '0' && records[offset] <= '9') {
                final int digit = records[offset++] - '0';
                require(length <= (records.length - digit) / 10, "Invalid Swift PAX record length");
                length = length * 10 + digit;
            }
            require(offset > start && offset < records.length && records[offset++] == ' '
                    && length > offset - start + 2 && length <= records.length - start,
                    "Invalid Swift PAX record length");
            final int end = start + length;
            require(records[end - 1] == '\n', "Invalid Swift PAX record terminator");
            final int keyStart = offset;
            while (offset < end - 1 && records[offset] != '=') offset++;
            require(offset > keyStart && offset < end - 1, "Invalid Swift PAX field");
            final String key = new String(records, keyStart, offset - keyStart, StandardCharsets.UTF_8);
            if (key.equals("size")) {
                final String value = new String(records, offset + 1, end - offset - 2,
                        StandardCharsets.UTF_8);
                require(value.isEmpty() || value.matches("[0-9]{1,19}"), "Invalid Swift PAX size");
                try {
                    previous = value.isEmpty() ? -1L : Long.parseLong(value);
                } catch (NumberFormatException e) {
                    throw new IOException("Invalid Swift PAX size", e);
                }
                require(previous <= MAX_FILE_BYTES, "Swift PAX size exceeds the import limit");
            }
            offset = end;
        }
        return previous;
    }
}
