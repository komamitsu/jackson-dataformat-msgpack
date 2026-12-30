//
// MessagePack for Java
//
//    Licensed under the Apache License, Version 2.0 (the "License");
//    you may not use this file except in compliance with the License.
//    You may obtain a copy of the License at
//
//        http://www.apache.org/licenses/LICENSE-2.0
//
//    Unless required by applicable law or agreed to in writing, software
//    distributed under the License is distributed on an "AS IS" BASIS,
//    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
//    See the License for the specific language governing permissions and
//    limitations under the License.
//
package org.komamitsu.jackson.dataformat.msgpack;

import org.komamitsu.jackson.dataformat.msgpack.MessageFormat.Code;
import tools.jackson.core.io.IOContext;
import tools.jackson.core.sym.ByteQuadsCanonicalizer;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Arrays;

/**
 * Decodes MessagePack values from an {@link InputStream} through a buffer borrowed from
 * Jackson's {@link IOContext}, or directly from a caller-supplied byte array with no copy.
 * Running out of input in the middle of a value raises {@link EOFException}.
 */
final class MessagePackReader
{
    // The most that is allocated on the word of a length header alone. Beyond it, memory is
    // only committed as fast as the stream delivers data.
    @VisibleForTesting
    static final int MAX_UNVERIFIED_ALLOCATION = 256 * 1024;

    private final IOContext ioContext;
    private final InputStream in;
    private final boolean readAhead;
    private final boolean recyclable;
    private byte[] buf;
    private int pos;
    private int end;
    // Added to pos to get the total number of bytes consumed. Negative for an array
    // source starting at an offset, whose buf[0] precedes the first byte of the input.
    private long posBase;
    // Scratch for property names longer than 12 bytes, see readName.
    private int[] quadBuffer;

    /**
     * @param readAhead whether the stream may be read past the current value. Pass false
     *                  when the caller keeps using the stream after this reader is done,
     *                  so that it is left positioned at the next value.
     */
    MessagePackReader(IOContext ioContext, InputStream in, boolean readAhead)
    {
        this.ioContext = ioContext;
        this.in = in;
        this.readAhead = readAhead;
        this.recyclable = true;
        this.buf = ioContext.allocReadIOBuffer();
    }

    MessagePackReader(byte[] data, int offset, int length)
    {
        this.ioContext = null;
        this.in = null;
        this.readAhead = false;
        this.recyclable = false;
        this.buf = data;
        this.pos = offset;
        this.end = offset + length;
        this.posBase = -offset;
    }

    long getTotalReadBytes()
    {
        assert posBase + pos >= 0;
        return posBase + pos;
    }

    /**
     * Whether another value begins here. Despite the name this is not a passive check: on a
     * stream with an empty buffer it blocks for one more byte and may compact the buffer,
     * which moves pos and posBase. It does not consume the byte it waits for.
     */
    boolean hasNext() throws IOException
    {
        if (pos < end) {
            return true;
        }
        return in != null && fillAtLeast(1);
    }

    /**
     * The format byte of the next value, left unconsumed. May read from the stream to get it.
     */
    MessageFormat getNextFormat() throws IOException
    {
        ensure(1);
        return MessageFormat.valueOf(buf[pos]);
    }

    void unpackNil() throws IOException
    {
        expect(Code.NIL, "nil");
    }

    boolean unpackBoolean() throws IOException
    {
        byte b = readByte();
        if (b == Code.TRUE) {
            return true;
        }
        if (b == Code.FALSE) {
            return false;
        }
        throw unexpected(b, "boolean");
    }

    long unpackLong() throws IOException
    {
        byte b = readByte();
        if (isFixInt(b)) {
            return b;
        }
        switch (b) {
            case Code.UINT8:
                return readByte() & 0xff;
            case Code.UINT16:
                return readShort() & 0xffff;
            case Code.UINT32:
                return readInt() & 0xffffffffL;
            case Code.UINT64:
                long u64 = readLong();
                if (u64 < 0) {
                    throw new IOException("Unsigned 64-bit integer " + Long.toUnsignedString(u64) + " does not fit in a long");
                }
                return u64;
            case Code.INT8:
                return readByte();
            case Code.INT16:
                return readShort();
            case Code.INT32:
                return readInt();
            case Code.INT64:
                return readLong();
            default:
                throw unexpected(b, "integer");
        }
    }

    BigInteger unpackBigInteger() throws IOException
    {
        ensure(1);
        if (buf[pos] == Code.UINT64) {
            pos++;
            long u64 = readLong();
            if (u64 < 0) {
                return BigInteger.valueOf(u64 & Long.MAX_VALUE).setBit(63);
            }
            return BigInteger.valueOf(u64);
        }
        return BigInteger.valueOf(unpackLong());
    }

    double unpackDouble() throws IOException
    {
        byte b = readByte();
        if (b == Code.FLOAT32) {
            return Float.intBitsToFloat(readInt());
        }
        if (b == Code.FLOAT64) {
            return Double.longBitsToDouble(readLong());
        }
        throw unexpected(b, "float");
    }

    String unpackString() throws IOException
    {
        return readString(unpackRawStringHeader());
    }

    /**
     * Reads the payload of a string whose header was already consumed with
     * {@link #unpackRawStringHeader()}, so the caller can check the declared length
     * against its limits before anything is allocated.
     */
    String readString(int len) throws IOException
    {
        if (len <= buf.length) {
            ensure(len);
            String s = new String(buf, pos, len, StandardCharsets.UTF_8);
            pos += len;
            return s;
        }
        return new String(readPayload(len), StandardCharsets.UTF_8);
    }

    /**
     * Reads a string payload as a property name. The raw bytes are looked up in the symbol
     * table first, so a name seen before is returned as the same String instance without
     * decoding or allocating. Mirrors how Jackson's own binary parsers handle names.
     */
    String readName(int len, ByteQuadsCanonicalizer symbols) throws IOException
    {
        if (len == 0) {
            return "";
        }
        if (len > buf.length) {
            // A name longer than the whole read buffer (8000 bytes by default) is not a real
            // property name. It is decoded like any string and deliberately kept out of the
            // shared symbol table, where it would only take up space.
            return readString(len);
        }
        ensure(len);
        final byte[] b = buf;
        final int p = pos;
        // Short names are padded with 0xff bytes, so a name that really holds a 0xff byte
        // could match a padded one. 0xff never occurs in valid UTF-8, so such a name is
        // malformed anyway and is decoded without the table.
        String name;
        if (len < 5) {
            int q = partialQuad(b, p, len);
            if (partialFF(q, len) != 0) {
                return readString(len);
            }
            name = symbols.findName(q);
            if (name == null) {
                name = symbols.addName(new String(b, p, len, StandardCharsets.UTF_8), q);
            }
        }
        else if (len < 9) {
            int q1 = quad(b, p);
            int q2 = partialQuad(b, p + 4, len - 4);
            if ((ffBytes(q1) | partialFF(q2, len - 4)) != 0) {
                return readString(len);
            }
            name = symbols.findName(q1, q2);
            if (name == null) {
                name = symbols.addName(new String(b, p, len, StandardCharsets.UTF_8), q1, q2);
            }
        }
        else if (len < 13) {
            int q1 = quad(b, p);
            int q2 = quad(b, p + 4);
            int q3 = partialQuad(b, p + 8, len - 8);
            if ((ffBytes(q1) | ffBytes(q2) | partialFF(q3, len - 8)) != 0) {
                return readString(len);
            }
            name = symbols.findName(q1, q2, q3);
            if (name == null) {
                name = symbols.addName(new String(b, p, len, StandardCharsets.UTF_8), q1, q2, q3);
            }
        }
        else {
            int qlen = (len + 3) >> 2;
            if (quadBuffer == null || quadBuffer.length < qlen) {
                quadBuffer = new int[qlen + 4];
            }
            int off = p;
            int remaining = len;
            int i = 0;
            int ff = 0;
            while (remaining > 3) {
                int q = quad(b, off);
                ff |= ffBytes(q);
                quadBuffer[i++] = q;
                off += 4;
                remaining -= 4;
            }
            if (remaining > 0) {
                int q = partialQuad(b, off, remaining);
                ff |= partialFF(q, remaining);
                quadBuffer[i++] = q;
            }
            if (ff != 0) {
                return readString(len);
            }
            name = symbols.findName(quadBuffer, qlen);
            if (name == null) {
                name = symbols.addName(new String(b, p, len, StandardCharsets.UTF_8), quadBuffer, qlen);
            }
        }
        pos += len;
        return name;
    }

    private static int quad(byte[] b, int off)
    {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16) | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    // The high bit of every byte of q that is 0xff, and no other bits.
    private static int ffBytes(int q)
    {
        return ((q & 0x7f7f7f7f) + 0x01010101) & q & 0x80808080;
    }

    // Same for the n real bytes of a partial quad, ignoring the padding.
    private static int partialFF(int q, int n)
    {
        return ffBytes(q) & (-1 >>> (32 - 8 * n));
    }

    // A quad holding 1 to 4 bytes. The first byte is padded with 1-bits above it so that a
    // name is distinguished from the same name followed by NUL bytes; the padding shifts out
    // when all four bytes are present.
    private static int partialQuad(byte[] b, int off, int n)
    {
        int q = (b[off] & 0xff) | 0xffffff00;
        for (int i = 1; i < n; i++) {
            q = (q << 8) + (b[off + i] & 0xff);
        }
        return q;
    }

    int unpackRawStringHeader() throws IOException
    {
        byte b = readByte();
        if ((b & 0xe0) == (Code.FIXSTR_PREFIX & 0xff)) {
            return b & 0x1f;
        }
        switch (b) {
            case Code.STR8:
                return readByte() & 0xff;
            case Code.STR16:
                return readShort() & 0xffff;
            case Code.STR32:
                return readLength(readInt(), "string");
            default:
                throw unexpected(b, "string");
        }
    }

    int unpackBinaryHeader() throws IOException
    {
        byte b = readByte();
        switch (b) {
            case Code.BIN8:
                return readByte() & 0xff;
            case Code.BIN16:
                return readShort() & 0xffff;
            case Code.BIN32:
                return readLength(readInt(), "binary");
            default:
                throw unexpected(b, "binary");
        }
    }

    int unpackArrayHeader() throws IOException
    {
        byte b = readByte();
        if ((b & 0xf0) == (Code.FIXARRAY_PREFIX & 0xff)) {
            return b & 0x0f;
        }
        switch (b) {
            case Code.ARRAY16:
                return readShort() & 0xffff;
            case Code.ARRAY32:
                return readLength(readInt(), "array");
            default:
                throw unexpected(b, "array");
        }
    }

    int unpackMapHeader() throws IOException
    {
        byte b = readByte();
        if ((b & 0xf0) == (Code.FIXMAP_PREFIX & 0xff)) {
            return b & 0x0f;
        }
        switch (b) {
            case Code.MAP16:
                return readShort() & 0xffff;
            case Code.MAP32:
                return readLength(readInt(), "map");
            default:
                throw unexpected(b, "map");
        }
    }

    ExtensionTypeHeader unpackExtensionTypeHeader() throws IOException
    {
        byte b = readByte();
        switch (b) {
            case Code.FIXEXT1:
                return new ExtensionTypeHeader(readByte(), 1);
            case Code.FIXEXT2:
                return new ExtensionTypeHeader(readByte(), 2);
            case Code.FIXEXT4:
                return new ExtensionTypeHeader(readByte(), 4);
            case Code.FIXEXT8:
                return new ExtensionTypeHeader(readByte(), 8);
            case Code.FIXEXT16:
                return new ExtensionTypeHeader(readByte(), 16);
            case Code.EXT8: {
                int len = readByte() & 0xff;
                return new ExtensionTypeHeader(readByte(), len);
            }
            case Code.EXT16: {
                int len = readShort() & 0xffff;
                return new ExtensionTypeHeader(readByte(), len);
            }
            case Code.EXT32: {
                int len = readLength(readInt(), "extension");
                return new ExtensionTypeHeader(readByte(), len);
            }
            default:
                throw unexpected(b, "extension");
        }
    }

    Instant unpackTimestamp(ExtensionTypeHeader header) throws IOException
    {
        if (header.getType() != Code.EXT_TIMESTAMP) {
            throw new IOException("Expected extension type -1 for a timestamp but got " + header.getType());
        }
        switch (header.getLength()) {
            case 4:
                return Instant.ofEpochSecond(readInt() & 0xffffffffL);
            case 8: {
                long data64 = readLong();
                return Instant.ofEpochSecond(data64 & 0x3ffffffffL, checkedNanos(data64 >>> 34));
            }
            case 12: {
                long nsec = readInt() & 0xffffffffL;
                long sec = readLong();
                return checkedInstant(sec, checkedNanos(nsec));
            }
            default:
                throw new IOException("Timestamp extension has unexpected length " + header.getLength());
        }
    }

    // Only the 96-bit form can hold seconds outside the range of Instant, which reports them
    // with an unchecked exception that callers do not expect from malformed input.
    private static Instant checkedInstant(long sec, long nsec) throws IOException
    {
        try {
            return Instant.ofEpochSecond(sec, nsec);
        }
        catch (DateTimeException e) {
            throw new IOException("Timestamp seconds out of range: " + sec, e);
        }
    }

    // The spec caps the field at 999999999; Instant would carry anything larger into the seconds.
    private static long checkedNanos(long nsec) throws IOException
    {
        if (nsec > 999_999_999L) {
            throw new IOException("Timestamp nanoseconds out of range: " + nsec);
        }
        return nsec;
    }

    /**
     * Reads a payload of a declared length. The length may come from a hostile input, so it is
     * never trusted with a large allocation. An array source is checked against what it holds.
     * A stream gets the full size at once only if it reports that much as available, as one
     * over memory or a file does. Otherwise the result starts at
     * {@link #MAX_UNVERIFIED_ALLOCATION} and doubles each time the data received has filled it.
     */
    byte[] readPayload(int len) throws IOException
    {
        int buffered = end - pos;
        if (len <= buffered) {
            byte[] result = Arrays.copyOfRange(buf, pos, pos + len);
            pos += len;
            return result;
        }
        if (in == null) {
            throw eof();
        }
        int unverified = Math.max(buffered, MAX_UNVERIFIED_ALLOCATION);
        boolean allocateInFull = len <= unverified || in.available() >= len - buffered;
        byte[] result = new byte[allocateInFull ? len : unverified];
        System.arraycopy(buf, pos, result, 0, buffered);
        // The buffer is drained; read the rest straight into the result.
        posBase += end;
        pos = 0;
        end = 0;
        int filled = buffered;
        while (filled < len) {
            if (filled == result.length) {
                result = Arrays.copyOf(result, (int) Math.min(len, 2L * filled));
            }
            int n = in.read(result, filled, result.length - filled);
            if (n < 0) {
                throw eof();
            }
            filled += n;
        }
        posBase += len - buffered;
        return result;
    }

    /**
     * Closes the stream this reader was given, if any. Nothing else here needs closing; the
     * buffer goes back to the pool through {@link #releaseBuffer()}, which the caller runs
     * whether or not the source is closed.
     */
    void closeSource() throws IOException
    {
        if (in != null) {
            in.close();
        }
    }

    /**
     * Returns the borrowed buffer to the IOContext. The reader is unusable afterwards.
     */
    void releaseBuffer()
    {
        byte[] b = buf;
        if (recyclable && b != null) {
            buf = null;
            ioContext.releaseReadIOBuffer(b);
        }
    }

    private static boolean isFixInt(byte b)
    {
        return b >= 0 || (b & 0xe0) == (Code.NEGFIXINT_PREFIX & 0xff);
    }

    private void expect(byte code, String what) throws IOException
    {
        byte b = readByte();
        if (b != code) {
            throw unexpected(b, what);
        }
    }

    private static IOException unexpected(byte b, String expected)
    {
        return new IOException(String.format("Expected %s but got format byte 0x%02x", expected, b & 0xff));
    }

    private static int readLength(int len, String what) throws IOException
    {
        if (len < 0) {
            throw new IOException(what + " length " + Integer.toUnsignedString(len) + " exceeds the supported maximum");
        }
        return len;
    }

    private static EOFException eof()
    {
        return new EOFException("Unexpected end of MessagePack input");
    }

    private byte readByte() throws IOException
    {
        ensure(1);
        return buf[pos++];
    }

    private short readShort() throws IOException
    {
        ensure(2);
        short v = (short) (((buf[pos] & 0xff) << 8) | (buf[pos + 1] & 0xff));
        pos += 2;
        return v;
    }

    private int readInt() throws IOException
    {
        ensure(4);
        int v = ((buf[pos] & 0xff) << 24)
                | ((buf[pos + 1] & 0xff) << 16)
                | ((buf[pos + 2] & 0xff) << 8)
                | (buf[pos + 3] & 0xff);
        pos += 4;
        return v;
    }

    private long readLong() throws IOException
    {
        ensure(8);
        long hi = readInt() & 0xffffffffL;
        long lo = readInt() & 0xffffffffL;
        return (hi << 32) | lo;
    }

    // Ensures n bytes are available from pos. Callers only ask for at most the buffer size.
    private void ensure(int n) throws IOException
    {
        if (end - pos >= n) {
            return;
        }
        if (in == null || !fillAtLeast(n)) {
            throw eof();
        }
    }

    // Moves unread bytes to the start of the buffer and reads until n are available.
    // Returns false if the stream ends first.
    private boolean fillAtLeast(int n) throws IOException
    {
        assert n <= buf.length;
        int available = end - pos;
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, available);
            posBase += pos;
            pos = 0;
            end = available;
        }
        while (end < n) {
            int r = in.read(buf, end, readAhead ? buf.length - end : n - end);
            if (r < 0) {
                return false;
            }
            end += r;
        }
        return true;
    }
}
