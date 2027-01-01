package org.rostislav.quickdrop.storage;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** Buffers to a temp file and uploads it on the first {@link #close()}. */
final class UploadOnCloseOutputStream extends FilterOutputStream {
    private final Path tmp;
    private final Upload upload;
    private boolean closed;

    static OutputStream create(String tmpPrefix, Upload upload) throws IOException {
        Path tmp = Files.createTempFile(tmpPrefix, ".tmp");
        return new UploadOnCloseOutputStream(Files.newOutputStream(tmp), tmp, upload);
    }

    private UploadOnCloseOutputStream(OutputStream buffer, Path tmp, Upload upload) {
        super(buffer);
        this.tmp = tmp;
        this.upload = upload;
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        out.write(b, off, len);
    }

    // Wrapping streams and try-with-resources may both close this stream.
    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            out.close();
            upload.from(tmp);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @FunctionalInterface
    interface Upload {
        void from(Path file) throws IOException;
    }
}
