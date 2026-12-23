package org.apache.jackrabbit.core.version;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.SimpleCredentials;
import javax.jcr.UnsupportedRepositoryOperationException;
import javax.jcr.version.VersionManager;

import junit.framework.TestCase;

import org.apache.commons.io.FileUtils;
import org.apache.jackrabbit.core.RepositoryContext;
import org.apache.jackrabbit.core.config.RepositoryConfig;
import org.apache.jackrabbit.core.fs.FileSystemResource;
import org.apache.jackrabbit.core.id.NodeId;
import org.apache.jackrabbit.core.persistence.pool.BundleDbPersistenceManager;
import org.apache.jackrabbit.core.state.LocalItemStateManager;

/**
 * Tests that a cluster node follows a removal of the version storage that another cluster node ran.
 * Two repositories share one database, as two servers of a cluster do. The state of
 * {@link LegacyVersioning} is global to the JVM, so the follower starts last and owns it, and a test
 * gives it back the state that its own JVM would have after a removal by the other repository.
 */
public class VersionStorageRemovalFollowTest extends TestCase {

    private static final File HOME = new File("target", "VersionStorageRemovalFollowTest");

    private static final String CONFIGURATION = "./src/test/resources/org/apache/jackrabbit/core/cluster/repository-h2.xml";

    private static final String VERSION_PERSISTENCE_MANAGER =
            "<PersistenceManager class=\"org.apache.jackrabbit.core.persistence.pool.H2PersistenceManager\">\n"
                    + "            <param name=\"url\" value=\"jdbc:h2:${rep.home}/../db\"/>\n"
                    + "            <param name=\"schemaObjectPrefix\" value=\"version_\"/>";

    /** Longer than any test, so only the test calls the method under test. */
    private static final String NO_PERIODIC_SYNC = "3600000";

    private RepositoryContext remover;

    private RepositoryContext follower;

    private NodeId historyId;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
        FileUtils.deleteDirectory(HOME);
        writeConfiguration("remover", NO_PERIODIC_SYNC);
        writeConfiguration("follower", NO_PERIODIC_SYNC);

        remover = start("remover");
        Session session = login(remover);
        Node node = session.getRootNode().addNode("a", "nt:unstructured");
        node.addMixin("mix:versionable");
        session.save();
        VersionManager vm = session.getWorkspace().getVersionManager();
        vm.checkin("/a");
        vm.checkout("/a");
        historyId = NodeId.valueOf(vm.getVersionHistory("/a").getIdentifier());
        session.logout();
        remover = stop(remover);

        System.setProperty(LegacyVersioning.WRITES_PROPERTY, "false");
        remover = start("remover");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            follower = stop(follower);
            remover = stop(remover);
        } finally {
            System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
            ControlledPersistenceManager.failNextEviction(false);
            ControlledPersistenceManager.beforeNextExists(null);
            FailingSyncJournal.failSyncs(false);
            FileUtils.deleteDirectory(HOME);
            super.tearDown();
        }
    }

    public void testFollowerForgetsTheRemovedVersions() throws Exception {
        follower = start("follower");
        InternalVersionManagerImpl manager = follower.getInternalVersionManager();
        readHistoryIntoTheCaches();

        removeOnTheOtherNode();
        assertHistoryCached(true);

        manager.followRemoval();

        assertTrue(LegacyVersioning.isRemoved());
        assertHistoryCached(false);
        assertNoVersionInANewSession();
    }

    public void testFollowerKeepsTheVersionsWithNoRemoval() throws Exception {
        follower = start("follower");
        readHistoryIntoTheCaches();

        follower.getInternalVersionManager().followRemoval();

        assertFalse(LegacyVersioning.isRemoved());
        assertHistoryCached(true);
    }

    public void testFollowerChangesNothingWhileTheRemovalRuns() throws Exception {
        follower = start("follower");
        readHistoryIntoTheCaches();
        writeRecord("STARTED");

        follower.getInternalVersionManager().followRemoval();

        assertFalse(LegacyVersioning.isRemoved());
        assertHistoryCached(true);
    }

    public void testFollowerThatStartedDuringTheRemovalForgetsTheVersions() throws Exception {
        writeRecord("STARTED");
        follower = start("follower");
        assertTrue(LegacyVersioning.isRemoved());
        readHistoryIntoTheCaches();

        remover.getInternalVersionManager().removeAllVersions();
        assertHistoryCached(true);

        follower.getInternalVersionManager().followRemoval();

        assertTrue(LegacyVersioning.isRemoved());
        assertHistoryCached(false);
    }

    public void testFollowerThatStartedDuringACancelledRemovalReadsTheVersionsAgain() throws Exception {
        writeRecord("STARTED");
        follower = start("follower");
        assertTrue(LegacyVersioning.isRemoved());
        record().delete();

        follower.getInternalVersionManager().followRemoval();

        assertFalse(LegacyVersioning.isRemoved());
        assertTrue(LegacyVersioning.isDisabled());
        // a save keeps the link of the node to its history
        Session session = login(follower);
        try {
            session.getNode("/a").setProperty("p", "v");
            session.save();
            assertEquals(historyId.toString(), session.getNode("/a").getProperty("jcr:versionHistory").getString());
            assertEquals(2, session.getWorkspace().getVersionManager().getVersionHistory("/a").getAllVersions().getSize());
        } finally {
            session.logout();
        }
    }

    public void testWritesStayOffUntilTheNextStartAfterACancelledRemoval() throws Exception {
        System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
        writeRecord("STARTED");
        follower = start("follower");
        assertTrue(LegacyVersioning.isDisabled());
        record().delete();

        follower.getInternalVersionManager().followRemoval();

        assertFalse(LegacyVersioning.isRemoved());
        assertTrue(LegacyVersioning.isDisabled());
        stop(follower);
        follower = start("follower");
        assertFalse(LegacyVersioning.isDisabled());
    }

    public void testFollowerWithTheWritesOnTurnsThemOff() throws Exception {
        follower = start("follower");
        removeOnTheOtherNode();
        System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
        LegacyVersioning.configure(follower.getInternalVersionManager(), false);
        assertFalse(LegacyVersioning.isDisabled());

        follower.getInternalVersionManager().followRemoval();

        assertTrue(LegacyVersioning.isRemoved());
        assertTrue(LegacyVersioning.isDisabled());
    }

    public void testNodeThatRanTheRemovalReadsTheRecordNoMore() throws Exception {
        InternalVersionManagerImpl manager = remover.getInternalVersionManager();
        manager.removeAllVersions();
        // the next eviction and the next read of the record would show
        ControlledPersistenceManager.failNextEviction(true);
        manager.followRemoval();
        record().delete();
        manager.followRemoval();
        assertTrue(LegacyVersioning.isRemoved());
    }

    public void testNodeThatStartedAfterTheRemovalReadsTheRecordNoMore() throws Exception {
        remover.getInternalVersionManager().removeAllVersions();
        follower = start("follower");
        ControlledPersistenceManager.failNextEviction(true);
        follower.getInternalVersionManager().followRemoval();
        record().delete();
        follower.getInternalVersionManager().followRemoval();
        assertTrue(LegacyVersioning.isRemoved());
    }

    public void testFailedEvictionLeavesTheWorkToTheNextCall() throws Exception {
        follower = start("follower");
        InternalVersionManagerImpl manager = follower.getInternalVersionManager();
        readHistoryIntoTheCaches();
        removeOnTheOtherNode();
        ControlledPersistenceManager.failNextEviction(true);

        try {
            manager.followRemoval();
            fail("the eviction fails");
        } catch (IllegalStateException expected) {
            // the test refuses the eviction
        }
        assertFalse(LegacyVersioning.isRemoved());

        manager.followRemoval();
        assertTrue(LegacyVersioning.isRemoved());
        assertHistoryCached(false);
    }

    public void testRemovalDuringTheStartCountsAtTheEndOfTheStart() throws Exception {
        ControlledPersistenceManager.beforeNextExists(new Runnable() {
            public void run() {
                try {
                    remover.getInternalVersionManager().removeAllVersions();
                } catch (RepositoryException e) {
                    throw new IllegalStateException(e);
                }
            }
        });
        follower = start("follower");
        assertTrue(LegacyVersioning.isRemoved());

        // the start read the record before the end of the removal, so the node still has to follow it
        ControlledPersistenceManager.failNextEviction(true);
        try {
            follower.getInternalVersionManager().followRemoval();
            fail("the node empties its caches");
        } catch (IllegalStateException expected) {
            // the test refuses the eviction
        }
    }

    public void testRemovalOfThisNodeEndsTheWorkOfAFollowThatWaits() throws Exception {
        follower = start("follower");
        InternalVersionManagerImpl manager = follower.getInternalVersionManager();
        removeOnTheOtherNode();
        FollowThread follow = new FollowThread(manager);
        VersioningLock.WriteLock lock = manager.acquireWriteLock();
        try {
            follow.startAndWaitFor(VersioningLock.class, Thread.State.WAITING);
            manager.removeAllVersions();
            // a second eviction would show
            ControlledPersistenceManager.failNextEviction(true);
        } finally {
            lock.release();
        }
        follow.finish();
    }

    public void testRemovalThatStartsAgainKeepsTheVersionsRemoved() throws Exception {
        writeRecord("STARTED");
        follower = start("follower");
        InternalVersionManagerImpl manager = follower.getInternalVersionManager();
        record().delete();
        FollowThread follow = new FollowThread(manager);
        VersioningLock.WriteLock lock = manager.acquireWriteLock();
        try {
            follow.startAndWaitFor(VersioningLock.class, Thread.State.WAITING);
            writeRecord("STARTED");
        } finally {
            lock.release();
        }
        follow.finish();
        assertTrue(LegacyVersioning.isRemoved());
    }

    /**
     * A reader keeps the monitor of the local item state manager from its read of the shared state
     * to its write into the local cache, so an eviction in between would leave that state behind.
     */
    public void testEvictionWaitsForAReaderOfTheLocalCache() throws Exception {
        follower = start("follower");
        InternalVersionManagerImpl manager = follower.getInternalVersionManager();
        readHistoryIntoTheCaches();
        removeOnTheOtherNode();
        FollowThread follow = new FollowThread(manager);
        synchronized (manager.stateMgr) {
            follow.startAndWaitFor(LocalItemStateManager.class, Thread.State.BLOCKED);
            assertNotNull("the eviction ran beside the reader", manager.stateMgr.getItemState(historyId));
        }
        follow.finish();
        assertHistoryCached(false);
    }

    public void testClosedFollowerLeavesTheStateOfTheJvm() throws Exception {
        follower = start("follower");
        InternalVersionManagerImpl manager = follower.getInternalVersionManager();
        removeOnTheOtherNode();
        follower = stop(follower);

        manager.followRemoval();

        assertFalse(LegacyVersioning.isRemoved());
        assertFalse(LegacyVersioning.isDisabled());
    }

    public void testPeriodicLoopFollowsTheRemovalAlthoughItsSyncFails() throws Exception {
        writeConfiguration("follower", "50");
        follower = start("follower");
        readHistoryIntoTheCaches();
        FailingSyncJournal.failSyncs(true);
        long end = System.currentTimeMillis() + 30000;
        while (FailingSyncJournal.getFailures() == 0 && System.currentTimeMillis() < end) {
            Thread.sleep(5);
        }
        assertTrue("no periodic sync failed", FailingSyncJournal.getFailures() > 0);

        remover.getInternalVersionManager().removeAllVersions();

        while (follower.getInternalVersionManager().getSharedStateMgr().hasItemState(historyId)
                && System.currentTimeMillis() < end) {
            Thread.sleep(50);
        }
        assertHistoryCached(false);
    }

    /** Only the record says that a removal ended, so the periodic loop alone changes the state. */
    public void testPeriodicLoopFollowsTheRemovalAfterAFailedEviction() throws Exception {
        writeConfiguration("follower", "50");
        follower = start("follower");
        ControlledPersistenceManager.failNextEviction(true);

        writeRecord("COMPLETED");

        long end = System.currentTimeMillis() + 30000;
        while (!LegacyVersioning.isRemoved() && System.currentTimeMillis() < end) {
            Thread.sleep(50);
        }
        assertTrue("the loop did not follow the removal", LegacyVersioning.isRemoved());
        assertFalse("no eviction failed", ControlledPersistenceManager.isFailurePending());
    }

    public void testNewClusterHasNoRemovalToFollow() throws Exception {
        startNewCluster();
        assertEquals(VersionStorageRemovalRecord.State.COMPLETED, readRecord());
        assertTrue(LegacyVersioning.isRemoved());
        // a node that still follows a removal would empty its caches, and fail
        ControlledPersistenceManager.failNextEviction(true);
        remover.getInternalVersionManager().followRemoval();

        follower = start("follower");
        assertTrue(LegacyVersioning.isRemoved());
        follower.getInternalVersionManager().followRemoval();
        assertTrue(ControlledPersistenceManager.isFailurePending());
    }

    public void testNewClusterSavesAVersionableNodeWithNoVersion() throws Exception {
        startNewCluster();
        Session session = login(remover);
        try {
            Node node = session.getRootNode().addNode("a", "nt:unstructured");
            node.addMixin("mix:versionable");
            session.save();
            node.setProperty("p", "v");
            session.save();
            assertFalse(node.hasProperty("jcr:versionHistory"));
        } finally {
            session.logout();
        }
        follower = start("follower");
        assertNoVersionInANewSession();
    }

    /** The answer of the version API is the same as with a record: a new node has no history. */
    public void testNewRepositoryWithNoClusterGetsNoRecord() throws Exception {
        remover = stop(remover);
        FileUtils.deleteDirectory(HOME);
        writeConfiguration("remover", NO_PERIODIC_SYNC);
        File configuration = new File(new File(HOME, "remover"), "repository.xml");
        String xml = FileUtils.readFileToString(configuration, StandardCharsets.UTF_8);
        xml = xml.substring(0, xml.indexOf("<Cluster ")) + "</Repository>";
        FileUtils.writeStringToFile(configuration, xml, StandardCharsets.UTF_8);
        remover = start("remover");

        assertEquals(VersionStorageRemovalRecord.State.NONE, readRecord());
        assertFalse(LegacyVersioning.isRemoved());
        Session session = login(remover);
        try {
            session.getRootNode().addNode("a", "nt:unstructured").addMixin("mix:versionable");
            session.save();
            session.getWorkspace().getVersionManager().getVersionHistory("/a");
            fail("the node has no version history");
        } catch (UnsupportedRepositoryOperationException expected) {
            // no version was written
        } finally {
            session.logout();
        }
    }

    public void testNewClusterWithTheWritesOnGetsNoRecord() throws Exception {
        System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
        startNewCluster();
        assertEquals(VersionStorageRemovalRecord.State.NONE, readRecord());
        assertFalse(LegacyVersioning.isRemoved());
    }

    public void testRepositoryThatLostItsRootIdentifierKeepsItsVersions() throws Exception {
        new FileSystemResource(remover.getFileSystem(), "/meta/rootUUID").delete();
        follower = start("follower");
        assertEquals(VersionStorageRemovalRecord.State.NONE, readRecord());
        readHistoryIntoTheCaches();
    }

    /** The removal empties the tables, so the version storage has no root for a while. */
    public void testStartDuringTheRemovalKeepsItsRecord() throws Exception {
        ControlledPersistenceManager.beforeNextExists(new Runnable() {
            public void run() {
                try {
                    writeRecord("STARTED");
                    ((BundleDbPersistenceManager) remover.getInternalVersionManager().getPersistenceManager())
                            .removeAllContent();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        });
        follower = start("follower");
        assertEquals(VersionStorageRemovalRecord.State.STARTED, readRecord());
    }

    private void startNewCluster() throws Exception {
        remover = stop(remover);
        FileUtils.deleteDirectory(HOME);
        writeConfiguration("remover", NO_PERIODIC_SYNC);
        writeConfiguration("follower", NO_PERIODIC_SYNC);
        remover = start("remover");
    }

    private VersionStorageRemovalRecord.State readRecord() throws RepositoryException {
        return new VersionStorageRemovalRecord(remover.getFileSystem()).read();
    }

    /**
     * Calls the method under test on another thread, as the cluster node does.
     */
    private static final class FollowThread extends Thread {

        private final InternalVersionManagerImpl manager;

        private volatile Throwable failure;

        private FollowThread(InternalVersionManagerImpl manager) {
            this.manager = manager;
        }

        @Override
        public void run() {
            try {
                manager.followRemoval();
            } catch (Throwable e) {
                failure = e;
            }
        }

        /** Returns once the thread waits in the given class. */
        private void startAndWaitFor(Class<?> type, State state) throws InterruptedException {
            start();
            long end = System.currentTimeMillis() + 30000;
            while (System.currentTimeMillis() < end) {
                if (getState() == state && isIn(type)) {
                    return;
                }
                Thread.sleep(5);
            }
            fail("the thread does not wait in " + type.getName() + ": " + Arrays.toString(getStackTrace()));
        }

        private boolean isIn(Class<?> type) {
            for (StackTraceElement frame : getStackTrace()) {
                if (frame.getClassName().startsWith(type.getName())) {
                    return true;
                }
            }
            return false;
        }

        private void finish() throws InterruptedException {
            join(30000);
            assertFalse("the thread still runs", isAlive());
            assertNull("the thread failed: " + failure, failure);
        }
    }

    /**
     * Removes the versions on the other repository, then gives the follower the state of a JVM that
     * did not run the removal.
     */
    private void removeOnTheOtherNode() throws Exception {
        remover.getInternalVersionManager().removeAllVersions();
        LegacyVersioning.follow(follower.getInternalVersionManager(), false);
        assertFalse(LegacyVersioning.isRemoved());
    }

    /**
     * Loads the history into the cache of the persistence manager, of the shared item state manager,
     * of the provider and of the version manager.
     */
    private void readHistoryIntoTheCaches() throws Exception {
        InternalVersionManagerImpl manager = follower.getInternalVersionManager();
        manager.getSharedStateMgr().getItemState(historyId);
        manager.getVirtualItemStateProvider().getItemState(historyId);
        assertNotNull(manager.getItem(historyId));
        assertHistoryCached(true);
    }

    private void assertHistoryCached(boolean cached) throws Exception {
        InternalVersionManagerImpl manager = follower.getInternalVersionManager();
        assertEquals("the item", cached, manager.getItem(historyId) != null);
        assertEquals("the provider", cached, manager.getVirtualItemStateProvider().hasItemState(historyId));
        assertEquals("the shared state", cached, manager.getSharedStateMgr().hasItemState(historyId));
        assertEquals("the bundle", cached, manager.getPersistenceManager().exists(historyId));
    }

    private void assertNoVersionInANewSession() throws Exception {
        Session session = login(follower);
        try {
            assertFalse(session.getNode("/jcr:system/jcr:versionStorage").hasNodes());
            try {
                session.getWorkspace().getVersionManager().getVersionHistory("/a");
                fail("the version history is removed");
            } catch (UnsupportedRepositoryOperationException expected) {
                // the version storage is removed
            }
        } finally {
            session.logout();
        }
    }

    private void writeRecord(String state) throws Exception {
        FileSystemResource record = record();
        record.makeParentDirs();
        try (OutputStream out = record.getOutputStream()) {
            out.write(state.getBytes(StandardCharsets.US_ASCII));
        }
    }

    private FileSystemResource record() {
        return new FileSystemResource(remover.getFileSystem(), VersionStorageRemovalRecord.PATH);
    }

    private static void writeConfiguration(String name, String syncDelay) throws Exception {
        String xml = FileUtils.readFileToString(new File(CONFIGURATION), StandardCharsets.UTF_8);
        xml = replace(xml, "<Cluster>", "<Cluster id=\"" + name + "\" syncDelay=\"" + syncDelay + "\">");
        xml = replace(xml, VERSION_PERSISTENCE_MANAGER, VERSION_PERSISTENCE_MANAGER.replace(
                "org.apache.jackrabbit.core.persistence.pool.H2PersistenceManager",
                ControlledPersistenceManager.class.getName()));
        xml = replace(xml, "org.apache.jackrabbit.core.journal.DatabaseJournal", FailingSyncJournal.class.getName());
        FileUtils.writeStringToFile(new File(new File(HOME, name), "repository.xml"), xml, StandardCharsets.UTF_8);
    }

    private static String replace(String xml, String from, String to) {
        assertTrue("the configuration contains " + from, xml.contains(from));
        return xml.replace(from, to);
    }

    private static RepositoryContext start(String name) throws RepositoryException {
        return RepositoryContext.create(RepositoryConfig.create(new File(HOME, name)));
    }

    private static RepositoryContext stop(RepositoryContext context) {
        if (context != null) {
            context.getRepository().shutdown();
        }
        return null;
    }

    private static Session login(RepositoryContext context) throws RepositoryException {
        return context.getRepository().login(new SimpleCredentials("admin", "admin".toCharArray()));
    }
}
