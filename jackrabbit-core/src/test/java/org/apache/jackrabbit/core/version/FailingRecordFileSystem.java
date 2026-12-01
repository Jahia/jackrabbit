package org.apache.jackrabbit.core.version;

import java.io.IOException;
import java.io.OutputStream;

import org.apache.jackrabbit.core.fs.FileSystemException;
import org.apache.jackrabbit.core.fs.local.LocalFileSystem;

/**
 * A file system of the repository whose next write of the record of the removal fails as a full
 * disk does. The file exists and stays empty, and the write throws.
 */
public class FailingRecordFileSystem extends LocalFileSystem {

    private static volatile boolean failNextWrite;

    /**
     * Makes the next write of the record of the removal fail.
     */
    public static void failNextWrite() {
        failNextWrite = true;
    }

    @Override
    public OutputStream getOutputStream(String filePath) throws FileSystemException {
        final OutputStream out = super.getOutputStream(filePath);
        if (!failNextWrite || !VersionStorageRemovalRecord.PATH.equals(filePath)) {
            return out;
        }
        failNextWrite = false;
        return new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("No space left on device");
            }

            @Override
            public void close() throws IOException {
                out.close();
            }
        };
    }
}
