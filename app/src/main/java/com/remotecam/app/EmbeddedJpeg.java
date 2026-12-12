package com.remotecam.app;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Locates Canon preview data without searching raw sensor bytes for JPEG signatures. */
record EmbeddedJpeg(long offset, long length) {
    private static final long PREVIEW_UUID_HIGH = 0xeaf42b5e1c984b88L;
    private static final long PREVIEW_UUID_LOW = 0xb9fbb7dc406e4d16L;

    static EmbeddedJpeg find(byte[] prefix, long fileSize) {
        ByteBuffer data = ByteBuffer.wrap(prefix);
        if (data.limit() < 16 || fileSize < data.limit()) return null;
        if (data.getInt(4) == 0x66747970 && data.getInt(8) == 0x63727820)
            return cr3(data, fileSize);
        if (data.get(8) == 'C' && data.get(9) == 'R' && data.get(10) == 2)
            return cr2(data, fileSize);
        return null;
    }

    private static EmbeddedJpeg cr2(ByteBuffer data, long fileSize) {
        if (data.getShort(0) == 0x4949) data.order(ByteOrder.LITTLE_ENDIAN);
        else if (data.getShort(0) != 0x4d4d) return null;
        if (data.getShort(2) != 42) return null;
        long ifd = u32(data, 4);
        long rawIfd = u32(data, 12);
        for (int i = 0; i < 3 && ifd >= 16 && ifd != rawIfd && ifd <= data.limit() - 6; i++) {
            int p = (int) ifd;
            int count = data.getShort(p) & 0xffff;
            int next = p + 2 + 12 * count;
            if (next > data.limit() - 4) return null;
            long jpeg = 0, jpegSize = 0, strip = 0, stripSize = 0, compression = 0;
            for (p += 2; p < next; p += 12) {
                if (data.getInt(p + 4) != 1) continue;
                long value = switch (data.getShort(p + 2)) {
                    case 3 -> data.getShort(p + 8) & 0xffff;
                    case 4 -> u32(data, p + 8);
                    default -> 0;
                };
                switch (data.getShort(p)) {
                    case 0x0103 -> compression = value;
                    case 0x0111 -> strip = value;
                    case 0x0117 -> stripSize = value;
                    case 0x0201 -> jpeg = value;
                    case 0x0202 -> jpegSize = value;
                }
            }
            EmbeddedJpeg range = valid(jpeg, jpegSize, fileSize);
            if (range == null && i == 0 && (compression == 6 || compression == 7))
                range = valid(strip, stripSize, fileSize);
            if (range != null) return range;
            long following = u32(data, next);
            if (following == ifd) break;
            ifd = following;
        }
        return null;
    }

    private static EmbeddedJpeg cr3(ByteBuffer data, long fileSize) {
        for (int pos = 0; pos <= data.limit() - 8; ) {
            long size = u32(data, pos);
            int header = 8;
            if (size == 1) {
                if (pos > data.limit() - 16) return null;
                size = data.getLong(pos + 8);
                header = 16;
            } else if (size == 0) size = fileSize - pos;
            if (size < header || size > fileSize - pos) return null;
            int payload = pos + header;
            if (data.getInt(pos + 4) == 0x75756964 && size >= header + 16
                    && payload <= data.limit() - 16
                    && data.getLong(payload) == PREVIEW_UUID_HIGH && data.getLong(payload + 8) == PREVIEW_UUID_LOW) {
                // Canon preview UUIDs can put an eight-byte preamble before the PRVW box.
                for (int preamble : new int[]{0, 8}) {
                    int box = payload + 16 + preamble;
                    if (box > data.limit() - 24 || box + 24 > pos + size || data.getInt(box + 4) != 0x50525657)
                        continue;
                    long boxSize = u32(data, box), jpegSize = u32(data, box + 20);
                    if (boxSize >= 24 && boxSize <= pos + size - box && jpegSize <= boxSize - 24)
                        return valid(box + 24L, jpegSize, fileSize);
                }
                return null;
            }
            if (size > data.limit() - pos) return null;
            pos += (int) size;
        }
        return null;
    }

    private static EmbeddedJpeg valid(long offset, long length, long fileSize) {
        return offset >= 16 && length >= 4 && offset <= fileSize && length <= fileSize - offset
                ? new EmbeddedJpeg(offset, length) : null;
    }

    private static long u32(ByteBuffer data, int index) {
        return Integer.toUnsignedLong(data.getInt(index));
    }
}
