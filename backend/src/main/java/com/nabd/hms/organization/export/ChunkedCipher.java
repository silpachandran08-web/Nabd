package com.nabd.hms.organization.export;

import com.nabd.hms.common.FieldCipher;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;

/**
 * ADM-015: authenticated encryption of an archive of any size in 1 MiB frames, so neither the export nor the download holds the
 * archive in memory. Each frame is [int length][FieldCipher blob] bound to (clinic, job, frame number, last-frame flag): frames
 * cannot be reordered, dropped or cut short without the decryption failing.
 */
final class ChunkedCipher {

    static final int FRAME = 1 << 20;

    private ChunkedCipher() {
    }

    private static FieldCipher.Aad aad(UUID tenant, UUID job, long n, boolean last) {
        return FieldCipher.Aad.of(tenant, "data_export_jobs", "archive", job + ":" + n + (last ? ":last" : ""));
    }

    static final class Encrypting extends OutputStream {
        private final OutputStream out;
        private final FieldCipher cipher;
        private final UUID tenant;
        private final UUID job;
        private final byte[] buf = new byte[FRAME];
        private int len;
        private long n;
        private boolean closed;

        Encrypting(OutputStream out, FieldCipher cipher, UUID tenant, UUID job) {
            this.out = out;
            this.cipher = cipher;
            this.tenant = tenant;
            this.job = job;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int l) throws IOException {
            while (l > 0) {
                if (len == FRAME) { // more data follows, so this frame is not the last
                    flush(false);
                }
                int c = Math.min(l, FRAME - len);
                System.arraycopy(b, off, buf, len, c);
                len += c;
                off += c;
                l -= c;
            }
        }

        private void flush(boolean last) throws IOException {
            byte[] blob = cipher.encrypt(java.util.Arrays.copyOf(buf, len), aad(tenant, job, n++, last));
            new java.io.DataOutputStream(out).writeInt(blob.length);
            out.write(blob);
            len = 0;
        }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                flush(true);
                out.close();
            }
        }
    }

    static final class Decrypting extends InputStream {
        private final DataInputStream in;
        private final FieldCipher cipher;
        private final UUID tenant;
        private final UUID job;
        private byte[] cur = new byte[0];
        private int pos;
        private long n;
        private int pendingLen = -1;
        private boolean done;

        Decrypting(InputStream in, FieldCipher cipher, UUID tenant, UUID job) {
            this.in = new DataInputStream(in);
            this.cipher = cipher;
            this.tenant = tenant;
            this.job = job;
        }

        private int readLen() throws IOException {
            try {
                return in.readInt();
            } catch (EOFException e) {
                return -1;
            }
        }

        private boolean fill() throws IOException {
            while (pos >= cur.length) {
                if (done) {
                    return false;
                }
                int l = pendingLen >= 0 ? pendingLen : readLen();
                if (l < 0) {
                    throw new IOException("export archive is truncated");
                }
                byte[] blob = in.readNBytes(l);
                if (blob.length != l) {
                    throw new IOException("export archive is truncated");
                }
                pendingLen = readLen(); // -1 at the end of the object: this frame must then be the last one
                boolean last = pendingLen < 0;
                cur = cipher.decrypt(blob, aad(tenant, job, n++, last));
                pos = 0;
                done = last;
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            return fill() ? cur[pos++] & 0xff : -1;
        }

        @Override
        public int read(byte[] b, int off, int l) throws IOException {
            if (l == 0) {
                return 0;
            }
            if (!fill()) {
                return -1;
            }
            int c = Math.min(l, cur.length - pos);
            System.arraycopy(cur, pos, b, off, c);
            pos += c;
            return c;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }
}
