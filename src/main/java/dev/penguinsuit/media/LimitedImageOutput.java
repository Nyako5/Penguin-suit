package dev.penguinsuit.media;

import java.io.IOException;
import java.util.Arrays;
import javax.imageio.stream.ImageOutputStreamImpl;

/** Seekable ImageIO output with a hard memory limit, no temporary files. */
public final class LimitedImageOutput extends ImageOutputStreamImpl {
    private byte[] buffer;
    private int size;
    private final int limit;
    private final String reason;

    public LimitedImageOutput(long limit, String reason) throws MediaException {
        if (limit < 1 || limit > Integer.MAX_VALUE - 8) throw new MediaException(reason);
        this.limit = (int) limit;
        this.reason = reason;
        buffer = new byte[Math.min(8192, this.limit)];
    }
    private void capacity(int n) throws IOException {
        if (streamPos > limit - (long)n) throw new MediaException(reason, streamPos + n, limit);
        if (streamPos + n > buffer.length)
            buffer = Arrays.copyOf(buffer, (int)Math.min(limit, Math.max(streamPos + n, (long)buffer.length * 2)));
    }
    @Override public int read() { bitOffset = 0; return streamPos >= size ? -1 : buffer[(int)streamPos++] & 255; }
    @Override public int read(byte[] b, int off, int len) {
        bitOffset = 0;
        if (len == 0) return 0;
        if (streamPos >= size) return -1;
        int n = Math.min(len, size - (int)streamPos);
        System.arraycopy(buffer, (int)streamPos, b, off, n);
        streamPos += n;
        return n;
    }
    @Override public void write(int value) throws IOException {
        flushBits(); capacity(1);
        buffer[(int)streamPos++] = (byte)value;
        size = Math.max(size, (int)streamPos);
    }
    @Override public void write(byte[] b, int off, int len) throws IOException {
        flushBits(); capacity(len);
        System.arraycopy(b, off, buffer, (int)streamPos, len);
        streamPos += len;
        size = Math.max(size, (int)streamPos);
    }
    @Override public long length() { return size; }
    public byte[] bytes() { return Arrays.copyOf(buffer, size); }
}
