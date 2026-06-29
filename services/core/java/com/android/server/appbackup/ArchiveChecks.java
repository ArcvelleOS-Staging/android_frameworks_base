// SPDX-License-Identifier: Apache-2.0
package com.android.server.appbackup;

import java.io.IOException;

final class ArchiveChecks {
    static final long MAX_BYTES = 1L << 40;

    private ArchiveChecks() {}

    static void require(boolean condition, String message) throws IOException {
        if (!condition) throw new IOException(message);
    }
}
