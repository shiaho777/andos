package dev.idroid.panel;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import java.io.FileDescriptor;
import java.io.IOException;

final class SharedScanout implements AutoCloseable {
    static final int REQUEST = 0x31534b48;
    static final int RELEASE = 0x52534b48;
    static final int FRAME = 0x46534b48;
    private long handle;

    void open(FileDescriptor[] descriptors, int capacity, int slots, int version) throws IOException {
        if (descriptors == null) throw new IOException("Missing shared frame descriptor");
        try {
            if (handle != 0 || descriptors.length != 1 || capacity != 1125 * 2436 * 4 || slots != 2 || version != 1)
                throw new IOException("Unexpected shared frame configuration");
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.dup(descriptors[0])) {
                handle = attach(fd.getFd());
                if (handle == 0) throw new IOException("Could not attach shared display");
            }
        } finally {
            for (FileDescriptor fd : descriptors)
                try { Os.close(fd); } catch (ErrnoException ignored) {}
        }
    }

    void submit(int width, int height, int sequence) throws IOException {
        if (handle == 0 || !present(handle, width, height, sequence))
            throw new IOException("Could not present shared frame " + sequence);
    }

    @Override
    public void close() {
        if (handle != 0) detach(handle);
        handle = 0;
    }

    private static native long attach(int fd);
    private static native boolean present(long handle, int width, int height, int sequence);
    private static native void detach(long handle);
}
