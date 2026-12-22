package org.apache.jackrabbit.core.version;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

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
            FailingEvictionPersistenceManager.failNextEviction(false);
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

    public void testWritesFollowTheParameterAgainAfterACancelledRemoval() throws Exception {
        System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
        writeRecord("STARTED");
        follower = start("follower");
        assertTrue(LegacyVersioning.isDisabled());
        record().delete();

        follower.getInternalVersionManager().followRemoval();

        assertFalse(LegacyVersioning.isDisabled());
    }

    public void testFollowerWithTheWritesOnTurnsThemOff() throws Exception {
        follower = start("follower");
        removeOnTheOtherNode();
        System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
        LegacyVersioning.follow(follower.getInternalVersionManager(), false);
        assertFalse(LegacyVersioning.isDisabled());

        follower.getInternalVersionManager().followRemoval();

        assertTrue(LegacyVersioning.isRemoved());
        assertTrue(LegacyVersioning.isDisabled());
    }

    public void testNodeThatRanTheRemovalReadsTheRecordNoMore() throws Exception {
        InternalVersionManagerImpl manager = remover.getInternalVersionManager();
        manager.removeAllVersions();
        // the next eviction and the next read of the record would show
        FailingEvictionPersistenceManager.failNextEviction(true);
        manager.followRemoval();
        record().delete();
        manager.followRemoval();
        assertTrue(LegacyVersioning.isRemoved());
    }

    public void testNodeThatStartedAfterTheRemovalReadsTheRecordNoMore() throws Exception {
        remover.getInternalVersionManager().removeAllVersions();
        follower = start("follower");
        FailingEvictionPersistenceManager.failNextEviction(true);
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
        FailingEvictionPersistenceManager.failNextEviction(true);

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

        remover.getInternalVersionManager().removeAllVersions();

        long end = System.currentTimeMillis() + 30000;
        while (follower.getInternalVersionManager().getSharedStateMgr().hasItemState(historyId)
                && System.currentTimeMillis() < end) {
            Thread.sleep(50);
        }
        assertTrue("no periodic sync failed", FailingSyncJournal.getFailures() > 0);
        assertHistoryCached(false);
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
                FailingEvictionPersistenceManager.class.getName()));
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
