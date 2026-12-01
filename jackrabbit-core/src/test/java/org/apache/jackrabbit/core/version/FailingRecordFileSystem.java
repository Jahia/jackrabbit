package org.apache.jackrabbit.core.version;

import java.io.IOException;
import java.io.OutputStream;

import org.apache.jackrabbit.core.fs.FileSystemException;
import org.apache.jackrabbit.core.fs.local.LocalFileSystem;

/**
 * A file system of the repository whose next write of the record of the removal fails. In the
 * mode {@link Failure#FULL_DISK}, the file exists and stays empty, and the write throws. In the mode
 * {@link Failure#LOST_CONNECTION}, the write creates no file and throws, and the next check of the
 * record throws too, so the record cannot be cleared.
 */
public class FailingRecordFileSystem extends LocalFileSystem {

    /**
     * How the next write of the record fails.
     */
    public enum Failure {
        /** No failure. */
        NONE,
        /** The file stays empty, and the write throws. */
        FULL_DISK,
        /** The write creates no file and throws, and the next check of the record throws. */
        LOST_CONNECTION
    }

    private static volatile Failure nextWrite = Failure.NONE;

    private static volatile boolean failNextCheck;

    /**
     * Makes the next write of the record of the removal fail as a full disk does.
     */
    public static void failNextWrite() {
        failNextWrite(Failure.FULL_DISK);
    }

    /**
     * Makes the next write of the record of the removal fail.
     *
     * @param failure how the write fails
     */
    public static void failNextWrite(Failure failure) {
        nextWrite = failure;
    }

    /**
     * Returns true while a failure of a write or of a check waits for its call.
     *
     * @return true when a failure is pending
     */
    public static boolean isFailurePending() {
        return nextWrite != Failure.NONE || failNextCheck;
    }

    /**
     * Removes every pending failure.
     */
    public static void reset() {
        nextWrite = Failure.NONE;
        failNextCheck = false;
    }

    @Override
    public boolean exists(String path) throws FileSystemException {
        if (failNextCheck && VersionStorageRemovalRecord.PATH.equals(path)) {
            failNextCheck = false;
            throw new FileSystemException("The connection to the file system is lost");
        }
        return super.exists(path);
    }

    @Override
    public OutputStream getOutputStream(String filePath) throws FileSystemException {
        if (!VersionStorageRemovalRecord.PATH.equals(filePath) || nextWrite == Failure.NONE) {
            return super.getOutputStream(filePath);
        }
        Failure failure = nextWrite;
        nextWrite = Failure.NONE;
        if (failure == Failure.LOST_CONNECTION) {
            failNextCheck = true;
            throw new FileSystemException("The connection to the file system is lost");
        }
        final OutputStream out = super.getOutputStream(filePath);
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
