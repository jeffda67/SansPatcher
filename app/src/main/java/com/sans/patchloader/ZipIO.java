package com.sans.patchloader;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipFile;

/**
 * Minimal ZIP reader/writer for APK patching, built for 1 GB APKs on a
 * phone: it never holds the whole archive in memory. The central directory
 * is parsed via RandomAccessFile, entries are streamed verbatim (untouched
 * entries stay byte-identical), and only the patched dex (1-2 MB) and the
 * payload .so are ever fully in memory.
 *
 * Alignment on write: 4-byte alignment for every entry, 16 KB alignment
 * for STORED .so entries (Android 11+ / 16 KB page requirement, same as
 * zipalign -p 4). Alignment is achieved with a 0x0000 padding extra field.
 *
 * Limitations (v1): no ZIP64, no encrypted entries, no data descriptors
 * (an entry with the data-descriptor flag is decompressed and recompressed
 * instead of copied raw).
 */
public final class ZipIO {

    public static final int METHOD_STORED = 0;
    public static final int METHOD_DEFLATED = 8;

    /** Alignment for STORED native libraries (16 KB page). */
    public static final int ALIGN_SO = 16384;
    /** Default alignment for everything else. */
    public static final int ALIGN_DEFAULT = 4;

    /** Central-directory metadata for one entry (no data). */
    public static final class EntryMeta {
        public String name;
        public int method;
        public int flags;
        public int dosTime;
        public int dosDate;
        public long crc;
        public long compressedSize;
        public long uncompressedSize;
        public int versionMadeBy = 20;
        public int externalAttrs = 0;
        /** Offset of the entry's data in the source file. */
        public long dataOffset;
    }

    private ZipIO() {
    }

    // ---------- index ----------

    /** Parses the central directory; loads no entry data. */
    public static List<EntryMeta> readIndex(File apk) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(apk, "r")) {
            long fileLen = raf.length();
            int eocd = findEocd(raf, fileLen);
            if (eocd < 0) {
                throw new IOException("not a zip file (no end-of-central-directory record)");
            }
            raf.seek(eocd + 10);
            int totalEntries = readU16(raf);
            raf.seek(eocd + 12);
            long cdSize = readU32(raf);
            long cdOffset = readU32(raf);
            if (totalEntries == 0xFFFF || cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL) {
                throw new IOException("ZIP64 archives are not supported in v1");
            }
            List<EntryMeta> metas = new ArrayList<>(totalEntries);
            // The central directory is small (tens of KB); read it whole,
            // then resolve each entry's data offset via its local header.
            raf.seek(cdOffset);
            byte[] cd = new byte[(int) cdSize];
            raf.readFully(cd);
            int p = 0;
            for (int i = 0; i < totalEntries; i++) {
                if (u32(cd, p) != 0x02014b50L) {
                    throw new IOException("bad central directory entry at " + (cdOffset + p));
                }
                EntryMeta m = new EntryMeta();
                m.versionMadeBy = u16(cd, p + 4);
                m.flags = u16(cd, p + 8);
                m.method = u16(cd, p + 10);
                m.dosTime = u16(cd, p + 12);
                m.dosDate = u16(cd, p + 14);
                m.crc = u32(cd, p + 16);
                m.compressedSize = u32(cd, p + 20);
                m.uncompressedSize = u32(cd, p + 24);
                int nameLen = u16(cd, p + 28);
                int extraLen = u16(cd, p + 30);
                int commentLen = u16(cd, p + 32);
                m.externalAttrs = (int) u32(cd, p + 38);
                long localOffset = u32(cd, p + 42);
                m.name = new String(cd, p + 46, nameLen, "UTF-8");
                if ((m.flags & 0x01) != 0) {
                    throw new IOException("encrypted entry not supported: " + m.name);
                }
                if (m.compressedSize == 0xFFFFFFFFL || m.uncompressedSize == 0xFFFFFFFFL) {
                    throw new IOException("ZIP64 entry not supported: " + m.name);
                }
                raf.seek(localOffset);
                if (readU32(raf) != 0x04034b50L) {
                    throw new IOException("bad local header for " + m.name);
                }
                raf.skipBytes(22);
                int localNameLen = readU16(raf);
                int localExtraLen = readU16(raf);
                m.dataOffset = localOffset + 30L + localNameLen + localExtraLen;
                metas.add(m);
                p += 46 + nameLen + extraLen + commentLen;
            }
            return metas;
        }
    }

    private static int findEocd(RandomAccessFile raf, long fileLen) throws IOException {
        int scanLen = (int) Math.min(fileLen, 65557L + 22);
        byte[] tail = new byte[scanLen];
        raf.seek(fileLen - scanLen);
        raf.readFully(tail);
        for (int i = scanLen - 22; i >= 0; i--) {
            if (u32(tail, i) == 0x06054b50L) return (int) (fileLen - scanLen) + i;
        }
        return -1;
    }

    /** Reads one entry's raw stored bytes (compressed form). */
    public static byte[] readEntryData(File apk, EntryMeta m) throws IOException {
        if ((m.flags & 0x08) != 0) {
            // Data descriptor: sizes are not in the headers.
            try (ZipFile zf = new ZipFile(apk)) {
                java.util.zip.ZipEntry ze = zf.getEntry(m.name);
                if (ze == null) throw new IOException("entry vanished: " + m.name);
                return zf.getInputStream(ze).readAllBytes();
            }
        }
        try (RandomAccessFile raf = new RandomAccessFile(apk, "r")) {
            raf.seek(m.dataOffset);
            byte[] data = new byte[(int) m.compressedSize];
            raf.readFully(data);
            return data;
        }
    }

    /** Opens a streaming view of one entry's raw stored bytes. */
    public static InputStream openEntryData(File apk, EntryMeta m) throws IOException {
        if ((m.flags & 0x08) != 0) {
            byte[] raw = readEntryData(apk, m);
            return new ByteArrayInputStream(deflate(raw));
        }
        RandomAccessFile raf = new RandomAccessFile(apk, "r");
        raf.seek(m.dataOffset);
        return new BoundedInputStream(raf, m.compressedSize);
    }

    /** InputStream over a bounded slice of a RandomAccessFile; closes the file. */
    public static final class BoundedInputStream extends InputStream {
        private final RandomAccessFile raf;
        private long remaining;

        public BoundedInputStream(RandomAccessFile raf, long length) {
            this.raf = raf;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = raf.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int n = raf.read(buf, off, (int) Math.min(len, remaining));
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public void close() throws IOException {
            raf.close();
        }
    }

    // ---------- writer ----------

    /**
     * Streaming ZIP writer. Entries are written in the order added; the
     * central directory is written on finish(). Data is streamed from the
     * given InputStream (exactly {@code dataLength} bytes are copied).
     */
    public static final class Writer implements Closeable {
        private final FileOutputStream out;
        private long pos = 0;
        private final List<CentralRecord> central = new ArrayList<>();

        private static final class CentralRecord {
            String name;
            int method;
            int flags;
            int dosTime;
            int dosDate;
            long crc;
            long compressedSize;
            long uncompressedSize;
            int versionMadeBy;
            int externalAttrs;
            long localOffset;
        }

        public Writer(File out) throws IOException {
            this.out = new FileOutputStream(out);
        }

        /**
         * Adds one entry. {@code data} is streamed (dataLength bytes).
         * {@code crc} / {@code uncompressedSize} are the values for the
         * UNCOMPRESSED data; {@code compressedSize} is dataLength.
         */
        public void addEntry(String name, int method, long crc, long uncompressedSize,
                int dosTime, int dosDate, int versionMadeBy, int externalAttrs,
                int alignment, InputStream data, long dataLength) throws IOException {
            byte[] nameBytes = name.getBytes("UTF-8");
            int align = alignment > 0 ? alignment : ALIGN_DEFAULT;
            long headerStart = pos;
            // Data starts after the local header (30) + name + extra field.
            // The extra field itself is 4 bytes of header (id + size) plus
            // the padding bytes, so the padding must account for those 4.
            int base = (int) ((headerStart + 30 + nameBytes.length) % align);
            int need = (align - base) % align;
            int extraLen;
            if (need == 0) {
                extraLen = 0;
            } else if (need >= 4) {
                extraLen = need;
            } else {
                extraLen = need + align;
            }
            int pad = extraLen == 0 ? 0 : extraLen - 4;
            long dataStart = headerStart + 30 + nameBytes.length + extraLen;
            if (dataStart % align != 0) {
                throw new IOException("alignment math failed for " + name);
            }
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            writeInt(h, 0x04034b50);
            writeShort(h, 20);
            writeShort(h, 0); // flags
            writeShort(h, method);
            writeShort(h, dosTime);
            writeShort(h, dosDate);
            writeInt(h, crc);
            writeInt(h, dataLength);
            writeInt(h, uncompressedSize);
            writeShort(h, nameBytes.length);
            writeShort(h, extraLen);
            out.write(h.toByteArray());
            out.write(nameBytes);
            if (pad > 0) {
                writeShort(out, 0x0000);
                writeShort(out, pad);
                out.write(new byte[pad]);
            }
            pos = dataStart;
            byte[] buf = new byte[65536];
            long remaining = dataLength;
            while (remaining > 0) {
                int n = data.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) throw new IOException("short stream for " + name);
                out.write(buf, 0, n);
                remaining -= n;
                pos += n;
            }
            CentralRecord r = new CentralRecord();
            r.name = name;
            r.method = method;
            r.flags = 0;
            r.dosTime = dosTime;
            r.dosDate = dosDate;
            r.crc = crc;
            r.compressedSize = dataLength;
            r.uncompressedSize = uncompressedSize;
            r.versionMadeBy = versionMadeBy;
            r.externalAttrs = externalAttrs;
            r.localOffset = headerStart;
            central.add(r);
        }

        public void finish() throws IOException {
            long cdStart = pos;
            for (CentralRecord r : central) {
                byte[] nameBytes = r.name.getBytes("UTF-8");
                ByteArrayOutputStream h = new ByteArrayOutputStream();
                writeInt(h, 0x02014b50);
                writeShort(h, r.versionMadeBy);
                writeShort(h, 20);
                writeShort(h, r.flags);
                writeShort(h, r.method);
                writeShort(h, r.dosTime);
                writeShort(h, r.dosDate);
                writeInt(h, r.crc);
                writeInt(h, r.compressedSize);
                writeInt(h, r.uncompressedSize);
                writeShort(h, nameBytes.length);
                writeShort(h, 0); // extra
                writeShort(h, 0); // comment
                writeShort(h, 0); // disk
                writeShort(h, 0); // internal attrs
                writeInt(h, r.externalAttrs);
                writeInt(h, r.localOffset);
                out.write(h.toByteArray());
                out.write(nameBytes);
                pos += 46L + nameBytes.length;
            }
            long cdSize = pos - cdStart;
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            writeInt(h, 0x06054b50);
            writeShort(h, 0);
            writeShort(h, 0);
            writeShort(h, central.size());
            writeShort(h, central.size());
            writeInt(h, cdSize);
            writeInt(h, cdStart);
            writeShort(h, 0);
            out.write(h.toByteArray());
            out.flush();
        }

        @Override
        public void close() throws IOException {
            out.close();
        }
    }

    // ---------- deflate helpers ----------

    /** Deflate raw bytes (ZIP DEFLATED entries are raw deflate, no zlib wrapper). */
    public static byte[] deflate(byte[] raw) {
        Deflater def = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        def.setInput(raw);
        def.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
        byte[] buf = new byte[65536];
        while (!def.finished()) {
            int n = def.deflate(buf);
            out.write(buf, 0, n);
        }
        def.end();
        return out.toByteArray();
    }

    /** CRC32 of raw (uncompressed) bytes. */
    public static long crcOf(byte[] raw) {
        CRC32 crc = new CRC32();
        crc.update(raw);
        return crc.getValue();
    }

    /**
     * Streams one data-descriptor entry out of the APK, CRCs and deflates
     * it into {@code outFile}, and returns {crc, uncompressedSize,
     * compressedSize}. Nothing bigger than the 64 KB buffer is ever in
     * RAM — v1.0's readEntryData()+deflate() pair held the whole entry
     * (115 MB for libil2cpp.so) in memory twice.
     */
    public static long[] deflateEntryToFile(File apk, EntryMeta m, File outFile)
            throws IOException {
        CRC32 crc = new CRC32();
        long uncompressed = 0;
        long compressed = 0;
        try (ZipFile zf = new ZipFile(apk)) {
            java.util.zip.ZipEntry ze = zf.getEntry(m.name);
            if (ze == null) throw new IOException("entry vanished: " + m.name);
            try (InputStream in = zf.getInputStream(ze);
                 FileOutputStream out = new FileOutputStream(outFile)) {
                Deflater def = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
                byte[] inBuf = new byte[65536];
                byte[] outBuf = new byte[65536];
                int n;
                while ((n = in.read(inBuf)) >= 0) {
                    crc.update(inBuf, 0, n);
                    uncompressed += n;
                    def.setInput(inBuf, 0, n);
                    while (!def.needsInput()) {
                        int d = def.deflate(outBuf);
                        if (d <= 0) break;
                        out.write(outBuf, 0, d);
                        compressed += d;
                    }
                }
                def.finish();
                while (!def.finished()) {
                    int d = def.deflate(outBuf);
                    if (d <= 0) break;
                    out.write(outBuf, 0, d);
                    compressed += d;
                }
                def.end();
            }
        }
        return new long[]{crc.getValue(), uncompressed, compressed};
    }

    // ---------- low-level ----------

    private static int readU16(RandomAccessFile raf) throws IOException {
        int b0 = raf.read();
        int b1 = raf.read();
        if (b0 < 0 || b1 < 0) throw new IOException("unexpected end of file");
        return b0 | (b1 << 8);
    }

    private static long readU32(RandomAccessFile raf) throws IOException {
        long b0 = raf.read();
        long b1 = raf.read();
        long b2 = raf.read();
        long b3 = raf.read();
        if (b0 < 0 || b1 < 0 || b2 < 0 || b3 < 0) {
            throw new IOException("unexpected end of file");
        }
        return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    private static void writeShort(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
    }

    private static void writeShort(FileOutputStream out, int v) throws IOException {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
    }

    private static void writeInt(ByteArrayOutputStream out, long v) {
        out.write((int) (v & 0xFF));
        out.write((int) ((v >>> 8) & 0xFF));
        out.write((int) ((v >>> 16) & 0xFF));
        out.write((int) ((v >>> 24) & 0xFF));
    }
}
