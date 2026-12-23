package org.apache.jackrabbit.core.version;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import javax.jcr.RepositoryException;

import junit.framework.TestCase;

import org.apache.jackrabbit.core.fs.FileSystem;
import org.apache.jackrabbit.core.fs.FileSystemException;

/**
 * Tests the read of the record of a removal while another cluster node removes that record.
 */
public class VersionStorageRemovalRecordTest extends TestCase {

    private final FileSystem fileSystem = mock(FileSystem.class);

    private final VersionStorageRemovalRecord record = new VersionStorageRemovalRecord(fileSystem);

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        doThrow(new FileSystemException("no such file")).when(fileSystem).getInputStream(VersionStorageRemovalRecord.PATH);
    }

    public void testRecordRemovedDuringTheReadIsNoRecord() throws Exception {
        when(fileSystem.exists(VersionStorageRemovalRecord.PATH)).thenReturn(true, false);

        assertEquals(VersionStorageRemovalRecord.State.NONE, record.read());
    }

    public void testUnreadableRecordFailsTheRead() throws Exception {
        when(fileSystem.exists(VersionStorageRemovalRecord.PATH)).thenReturn(true);

        try {
            record.read();
            fail("the record cannot be read");
        } catch (RepositoryException expected) {
            assertTrue(expected.getCause() instanceof FileSystemException);
        }
    }
}
