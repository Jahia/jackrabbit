package org.apache.jackrabbit.core;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.UUID;

import javax.jcr.ImportUUIDBehavior;
import javax.jcr.InvalidItemStateException;
import javax.jcr.Node;
import javax.jcr.PathNotFoundException;
import javax.jcr.PropertyType;
import javax.jcr.ReferentialIntegrityException;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.SimpleCredentials;
import javax.jcr.UnsupportedRepositoryOperationException;
import javax.jcr.Value;
import javax.jcr.nodetype.ConstraintViolationException;
import javax.jcr.nodetype.NodeTypeManager;
import javax.jcr.nodetype.NodeTypeTemplate;
import javax.jcr.version.Version;
import javax.jcr.version.VersionHistory;
import javax.jcr.version.VersionManager;

import junit.framework.TestCase;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.apache.jackrabbit.api.JackrabbitWorkspace;
import org.apache.jackrabbit.core.config.RepositoryConfig;
import org.apache.jackrabbit.core.fs.FileSystemResource;
import org.apache.jackrabbit.core.id.NodeId;
import org.apache.jackrabbit.core.id.PropertyId;
import org.apache.jackrabbit.core.persistence.IterablePersistenceManager;
import org.apache.jackrabbit.core.persistence.pool.BundleDbPersistenceManager;
import org.apache.jackrabbit.core.state.ChangeLog;
import org.apache.jackrabbit.core.state.ItemStateException;
import org.apache.jackrabbit.core.version.FailingTruncatePersistenceManager;
import org.apache.jackrabbit.core.version.FailingRecordFileSystem;
import org.apache.jackrabbit.core.version.InternalVersionHistory;
import org.apache.jackrabbit.core.version.InternalVersionManager;
import org.apache.jackrabbit.core.version.InternalVersionManagerImpl;
import org.apache.jackrabbit.core.version.InternalXAVersionManager;
import org.apache.jackrabbit.core.version.LegacyVersioning;
import org.apache.jackrabbit.core.version.VersionHistoryImpl;
import org.apache.jackrabbit.spi.Name;
import org.apache.jackrabbit.spi.commons.name.NameConstants;
import org.apache.jackrabbit.spi.commons.name.NameFactoryImpl;

/**
 * Tests the Jahia parameter that turns off the writes of the JCR versioning, and the removal of the
 * version storage, on a repository of its own. The state is global to the JVM, and the other tests
 * of the suite share one repository.
 */
public class LegacyVersioningTest extends TestCase {

    private static final File HOME = new File("target", "LegacyVersioningTest");

    private static final String RECORD = "/meta/versionStorageRemoval";

    private static final String[] VERSIONING_PROPERTIES = {
            "jcr:versionHistory", "jcr:baseVersion", "jcr:predecessors", "jcr:isCheckedOut",
            "jcr:mergeFailed", "jcr:activity", "jcr:configuration"};

    private RepositoryImpl repository;

    private Session session;

    protected void setUp() throws Exception {
        super.setUp();
        System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
        FileUtils.deleteDirectory(HOME);
        start();
    }

    protected void tearDown() throws Exception {
        try {
            stop();
        } finally {
            System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
            FailingTruncatePersistenceManager.fail(FailingTruncatePersistenceManager.Failure.FIRST_TRUNCATE);
            FailingRecordFileSystem.reset();
            FileUtils.deleteDirectory(HOME);
            super.tearDown();
        }
    }

    public void testWritesFollowTheParameterAtEachStart() throws Exception {
        assertFalse(LegacyVersioning.isDisabled());

        restartWithWritesOff();
        assertTrue(LegacyVersioning.isDisabled());
        assertFalse(LegacyVersioning.isRemoved());

        // no persistent state: the next start reads the parameter again
        stop();
        System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
        start();
        assertFalse(LegacyVersioning.isDisabled());
        Node node = addVersionableNode("a");
        assertTrue(node.hasProperty("jcr:versionHistory"));
    }

    public void testSaveCreatesNoVersionHistory() throws Exception {
        restartWithWritesOff();

        Node node = addVersionableNode("a");

        assertNoVersioningProperty(node);
        assertTrue(node.isCheckedOut());
        assertFalse(session.getNode("/jcr:system/jcr:versionStorage").hasNodes());
    }

    public void testNewNodeGetsNoVersioningPropertyBeforeTheSave() throws Exception {
        restartWithWritesOff();

        Node mixin = session.getRootNode().addNode("mixin");
        mixin.addMixin("mix:versionable");
        Node created = session.getRootNode().addNode("created", "nt:folder");
        created.addMixin("mix:simpleVersionable");

        assertFalse(mixin.hasProperty("jcr:isCheckedOut"));
        assertFalse(created.hasProperty("jcr:isCheckedOut"));
        assertTrue(mixin.isCheckedOut());
        session.save();
        assertNoVersioningProperty(mixin);
    }

    public void testHistoriesStayReadableUntilTheRemoval() throws Exception {
        Node node = addVersionableNode("a");
        VersionManager vm = session.getWorkspace().getVersionManager();
        for (int i = 0; i < 2; i++) {
            vm.checkin(node.getPath());
            vm.checkout(node.getPath());
        }
        vm.checkin(node.getPath());
        String historyId = vm.getVersionHistory(node.getPath()).getIdentifier();

        restartWithWritesOff();

        // a write on the node keeps its versioning properties, so the migration reads its history
        node = session.getNode("/a");
        assertTrue(node.isCheckedOut());
        node.setProperty("p", "after");
        session.save();
        vm = session.getWorkspace().getVersionManager();
        VersionHistory history = vm.getVersionHistory(node.getPath());
        assertEquals(historyId, history.getIdentifier());
        // the root version and three versions
        assertEquals(4, history.getAllVersions().getSize());
        assertNotNull(vm.getBaseVersion(node.getPath()));
        assertTrue(node.hasProperty("jcr:versionHistory"));
        assertTrue(node.hasProperty("jcr:baseVersion"));
    }

    public void testVersionWritesDoNothing() throws Exception {
        Node node = addVersionableNode("a");
        node.setProperty("p", "v1");
        session.save();
        VersionManager vm = session.getWorkspace().getVersionManager();
        Version checkedIn = vm.checkin(node.getPath());
        String versionName = checkedIn.getName();
        String versionId = checkedIn.getIdentifier();
        vm.checkout(node.getPath());
        vm.getVersionHistory(node.getPath()).addVersionLabel(versionName, "label", false);
        String activityId = vm.createActivity("activity").getIdentifier();
        node.setProperty("p", "v2");
        session.save();

        restartWithWritesOff();

        String path = "/a";
        VersionManager off = session.getWorkspace().getVersionManager();
        VersionHistory history = off.getVersionHistory(path);
        Version version = history.getVersion(versionName);
        Node current = session.getNode(path);
        Node activityNode = session.getNodeByIdentifier(activityId);

        // a check-in returns the base version, as for a node that is checked in already
        assertEquals(versionId, off.checkin(path).getIdentifier());
        assertEquals(versionId, off.checkpoint(path).getIdentifier());
        off.checkout(path);
        off.restore(path, version.getName(), true);
        off.restore(version, true);
        off.restoreByLabel(path, "label", true);
        current.restore(version, true);
        current.update("default");
        assertFalse(off.merge(path, "default", true).hasNext());
        off.doneMerge(path, version);
        off.cancelMerge(path, version);
        assertNull(off.createConfiguration(path));
        assertNull(off.createActivity("other"));
        off.removeActivity(activityNode);
        assertFalse(off.merge(activityNode).hasNext());
        history.addVersionLabel(version.getName(), "other", false);
        history.removeVersionLabel("label");
        history.removeVersion(version.getName());
        ((VersionHistoryImpl) history).removeVersionHistory();

        // nothing changed: the content, the history, its labels and the activity
        Session fresh = login();
        try {
            assertEquals("v2", fresh.getNode(path).getProperty("p").getString());
            VersionHistory read = fresh.getWorkspace().getVersionManager().getVersionHistory(path);
            assertEquals(2, read.getAllVersions().getSize());
            assertTrue(read.hasVersionLabel("label"));
            assertFalse(read.hasVersionLabel("other"));
            assertTrue(fresh.nodeExists(activityNode.getPath()));
        } finally {
            fresh.logout();
        }
    }

    public void testCheckInOfANodeWithNoBaseVersionReturnsNull() throws Exception {
        restartWithWritesOff();
        Node node = addVersionableNode("a");
        VersionManager vm = session.getWorkspace().getVersionManager();
        assertNull(vm.checkin(node.getPath()));
        assertNull(vm.checkpoint(node.getPath()));
        assertTrue(node.isCheckedOut());
    }

    public void testCheckInOfASimpleVersionableNodeReturnsItsBaseVersion() throws Exception {
        Node node = addSimpleVersionableNode("s");
        VersionManager vm = session.getWorkspace().getVersionManager();
        vm.checkin(node.getPath());
        vm.checkout(node.getPath());
        vm.checkin(node.getPath());
        vm.checkout(node.getPath());

        restartWithWritesOff();

        vm = session.getWorkspace().getVersionManager();
        String base = vm.getBaseVersion("/s").getName();
        Version checkedIn = vm.checkin("/s");
        assertNotNull(checkedIn);
        assertEquals(base, checkedIn.getName());
        Version checkpoint = vm.checkpoint("/s");
        assertNotNull(checkpoint);
        assertEquals(base, checkpoint.getName());
        assertEquals(base, vm.getBaseVersion("/s").getName());
    }

    public void testCheckInOfASimpleVersionableNodeWithNoHistoryReturnsNull() throws Exception {
        restartWithWritesOff();
        Node node = addSimpleVersionableNode("s");
        VersionManager vm = session.getWorkspace().getVersionManager();
        assertNull(vm.checkin(node.getPath()));
        assertNull(vm.checkpoint(node.getPath()));
    }

    public void testReadsOfASimpleVersionableNodeAfterTheRemovalThrow() throws Exception {
        Node node = addSimpleVersionableNode("s");
        session.getWorkspace().getVersionManager().checkin(node.getPath());

        restartWithWritesOff();
        versionManager().removeAllVersions();

        VersionManager vm = session.getWorkspace().getVersionManager();
        try {
            vm.getVersionHistory("/s");
            fail("the version history is removed");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the version storage is removed
        }
        try {
            vm.getBaseVersion("/s");
            fail("the base version is removed");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the version storage is removed
        }
        assertNull(vm.checkin("/s"));
    }

    public void testRepositoryCheckerChangesNothingWithTheWritesOff() throws Exception {
        restartWithWritesOff();
        Node node = addVersionableNode("a");
        assertFalse(node.hasProperty("jcr:versionHistory"));

        RepositoryChecker checker = new RepositoryChecker(
                repository.getWorkspaceInfo(session.getWorkspace().getName()).getPersistenceManager(),
                versionManager());
        checker.check(RepositoryImpl.ROOT_NODE_ID, true, true);

        Session fresh = login();
        try {
            Node checked = fresh.getNode("/a");
            assertTrue(checked.isNodeType("mix:versionable"));
            assertFalse(checked.hasProperty("jcr:versionHistory"));
        } finally {
            fresh.logout();
        }
    }

    public void testReadOfANodeWithNoHistoryThrows() throws Exception {
        restartWithWritesOff();
        Node node = addVersionableNode("a");
        VersionManager vm = session.getWorkspace().getVersionManager();
        try {
            vm.getVersionHistory(node.getPath());
            fail("a node with no version history has none to read");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the node was written with the writes off
        }
        try {
            vm.getBaseVersion(node.getPath());
            fail("a node with no base version has none to read");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the node was written with the writes off
        }
    }

    public void testCheckedInNodeAcceptsWrite() throws Exception {
        Node node = addVersionableNode("a");
        node.setProperty("p", "v1");
        session.save();
        session.getWorkspace().getVersionManager().checkin(node.getPath());
        assertFalse(node.isCheckedOut());

        restartWithWritesOff();

        node = session.getNode("/a");
        assertTrue(node.isCheckedOut());
        node.setProperty("p", "v2");
        session.save();
        assertEquals("v2", node.getProperty("p").getString());
    }

    public void testCopyCarriesNoVersioningProperty() throws Exception {
        addVersionableNode("a");

        restartWithWritesOff();

        session.getWorkspace().copy("/a", "/b");
        Node copy = session.getNode("/b");
        assertNoVersioningProperty(copy);
        assertTrue(session.getNode("/a").hasProperty("jcr:versionHistory"));
    }

    public void testRemoveAllVersions() throws Exception {
        Node node = addVersionableNode("a");
        VersionManager vm = session.getWorkspace().getVersionManager();
        for (int i = 0; i < 3; i++) {
            vm.checkin(node.getPath());
            vm.checkout(node.getPath());
        }
        assertTrue(session.getNode("/jcr:system/jcr:versionStorage").hasNodes());

        restartWithWritesOff();
        InternalVersionManagerImpl ivm = versionManager();
        assertFalse(ivm.isRemovalUnfinished());
        ivm.removeAllVersions();
        assertTrue(LegacyVersioning.isRemoved());
        assertFalse(ivm.isRemovalUnfinished());
        assertEquals("COMPLETED", readRecord());

        // a session opened before the removal keeps the item states it cached, so a new session reads
        Session fresh = login();
        try {
            Node storage = fresh.getNode("/jcr:system/jcr:versionStorage");
            assertFalse(storage.hasNodes());
            // the root of the version storage keeps only its primary type
            assertEquals(1, storage.getProperties().getSize());
        } finally {
            fresh.logout();
        }
        // jcr:system, the root of the version storage and the root of the activities remain
        IterablePersistenceManager pm = (IterablePersistenceManager) ivm.getPersistenceManager();
        assertEquals(3, pm.getAllNodeIds(null, 0).size());
        assertTrue(ivm.getPersistenceManager().exists(RepositoryImpl.SYSTEM_ROOT_NODE_ID));
        // jcr:system keeps its child entries, the roots of the version storage among them
        assertTrue(ivm.getPersistenceManager().load(RepositoryImpl.SYSTEM_ROOT_NODE_ID)
                .hasChildNodeEntry(RepositoryImpl.VERSION_STORAGE_NODE_ID));

        // the node that pointed to the removed history accepts a write, which cleans it
        node = session.getNode("/a");
        node.setProperty("p", "v");
        session.save();
        assertNoVersioningProperty(node);

        // the record survives a restart
        restartWithWritesOff();
        assertTrue(LegacyVersioning.isRemoved());
        assertFalse(versionManager().isRemovalUnfinished());
    }

    public void testReadsAfterTheRemovalReturnNoVersion() throws Exception {
        Node node = addVersionableNode("a");
        session.getWorkspace().getVersionManager().checkin(node.getPath());

        restartWithWritesOff();
        versionManager().removeAllVersions();

        // the node keeps its versioning properties until its next save, and has no version to read
        VersionManager vm = session.getWorkspace().getVersionManager();
        assertTrue(session.getNode("/a").hasProperty("jcr:baseVersion"));
        try {
            vm.getBaseVersion("/a");
            fail("the base version is removed");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the version storage is removed
        }
        try {
            vm.getVersionHistory("/a");
            fail("the version history is removed");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the version storage is removed
        }
    }

    public void testFailedFirstTruncateLeavesTheStorageAsItWas() throws Exception {
        Node node = addVersionableNode("a");
        session.getWorkspace().getVersionManager().checkin(node.getPath());
        useFailingPersistenceManager();

        restartWithWritesOff();
        try {
            versionManager().removeAllVersions();
            fail("the TRUNCATE fails");
        } catch (RepositoryException expected) {
            // no row is gone
        }
        assertStorageAsItWas();
    }

    public void testFailedReadBeforeTheTruncateLeavesTheStorageAsItWas() throws Exception {
        Node node = addVersionableNode("a");
        session.getWorkspace().getVersionManager().checkin(node.getPath());
        useFailingPersistenceManager();

        restartWithWritesOff();
        FailingTruncatePersistenceManager.fail(FailingTruncatePersistenceManager.Failure.LOAD_BEFORE_TRUNCATE);
        try {
            versionManager().removeAllVersions();
            fail("the read of jcr:system fails");
        } catch (RepositoryException expected) {
            // no TRUNCATE ran
        } finally {
            FailingTruncatePersistenceManager.fail(FailingTruncatePersistenceManager.Failure.FIRST_TRUNCATE);
        }
        assertStorageAsItWas();
    }

    public void testRuntimeFailureBeforeTheTruncateLeavesTheStorageAsItWas() throws Exception {
        Node node = addVersionableNode("a");
        session.getWorkspace().getVersionManager().checkin(node.getPath());
        useFailingPersistenceManager();

        restartWithWritesOff();
        FailingTruncatePersistenceManager.fail(FailingTruncatePersistenceManager.Failure.RUNTIME_BEFORE_TRUNCATE);
        try {
            versionManager().removeAllVersions();
            fail("the read of jcr:system fails");
        } catch (IllegalStateException expected) {
            // no TRUNCATE ran
        } finally {
            FailingTruncatePersistenceManager.fail(FailingTruncatePersistenceManager.Failure.FIRST_TRUNCATE);
        }
        assertStorageAsItWas();
    }

    public void testFailedWriteOfTheRecordLeavesTheStorageAsItWas() throws Exception {
        Node node = addVersionableNode("a");
        session.getWorkspace().getVersionManager().checkin(node.getPath());
        useFailingRecordFileSystem();

        restartWithWritesOff();
        FailingRecordFileSystem.failNextWrite();
        assertRemovalFailsOnTheWriteOfTheRecord();
        assertStorageAsItWas();
        // a restart reads no record either
        restartWithWritesOff();
        assertStorageAsItWas();
    }

    public void testFailedWriteAndFailedClearLeaveTheStorageAsItWas() throws Exception {
        Node node = addVersionableNode("a");
        session.getWorkspace().getVersionManager().checkin(node.getPath());
        useFailingRecordFileSystem();

        restartWithWritesOff();
        FailingRecordFileSystem.failNextWrite(FailingRecordFileSystem.Failure.LOST_CONNECTION);
        assertRemovalFailsOnTheWriteOfTheRecord();
        // no row was removed, so this JVM still reads the version storage
        assertStorageAsItWas();
        restartWithWritesOff();
        assertStorageAsItWas();
    }

    private void useFailingRecordFileSystem() throws Exception {
        replaceInConfiguration("<FileSystem class=\"org.apache.jackrabbit.core.fs.local.LocalFileSystem\">\n"
                        + "        <param name=\"path\" value=\"${rep.home}/repository\"/>",
                "<FileSystem class=\"org.apache.jackrabbit.core.version.FailingRecordFileSystem\">\n"
                        + "        <param name=\"path\" value=\"${rep.home}/repository\"/>");
    }

    private void assertRemovalFailsOnTheWriteOfTheRecord() throws Exception {
        try {
            versionManager().removeAllVersions();
            fail("the write of the record fails");
        } catch (RepositoryException expected) {
            assertTrue(expected.getMessage(),
                    expected.getMessage().startsWith("Unable to write the record of the removal"));
        }
        assertFalse(FailingRecordFileSystem.isFailurePending());
    }

    public void testRemovalThatFailsAfterItsFirstTruncateStaysUnfinished() throws Exception {
        Node node = addVersionableNode("a");
        session.getWorkspace().getVersionManager().checkin(node.getPath());
        useFailingPersistenceManager();

        restartWithWritesOff();
        FailingTruncatePersistenceManager.fail(FailingTruncatePersistenceManager.Failure.SECOND_TRUNCATE);
        try {
            versionManager().removeAllVersions();
            fail("the second TRUNCATE fails");
        } catch (RepositoryException expected) {
            // the first table is empty
        }
        assertEquals("STARTED", readRecord());
        assertTrue(LegacyVersioning.isRemoved());
        assertTrue(versionManager().isRemovalUnfinished());

        // a restart still reads the version storage as removed
        restartWithWritesOff();
        assertTrue(LegacyVersioning.isRemoved());
        assertTrue(versionManager().isRemovalUnfinished());
        // jcr:system came back after the failure
        assertTrue(versionManager().getPersistenceManager().exists(RepositoryImpl.SYSTEM_ROOT_NODE_ID));
    }

    public void testErrorAfterTheFirstTruncateKeepsTheRecord() throws Exception {
        Node node = addVersionableNode("a");
        session.getWorkspace().getVersionManager().checkin(node.getPath());
        useFailingPersistenceManager();

        restartWithWritesOff();
        FailingTruncatePersistenceManager.fail(FailingTruncatePersistenceManager.Failure.ERROR_AFTER_FIRST_TRUNCATE);
        try {
            versionManager().removeAllVersions();
            fail("an error follows the first TRUNCATE");
        } catch (LinkageError expected) {
            // the table of the references is empty
        }
        assertEquals("STARTED", readRecord());
        assertTrue(LegacyVersioning.isRemoved());

        restartWithWritesOff();
        assertTrue(LegacyVersioning.isRemoved());
        assertTrue(versionManager().isRemovalUnfinished());
    }

    public void testSaveAfterARemovalThatFailedAfterItsFirstTruncate() throws Exception {
        // a node of two workspaces shares one version history, so its references are counted twice
        Node node = addVersionableNode("a");
        session.getWorkspace().getVersionManager().checkpoint(node.getPath());
        ((JackrabbitWorkspace) session.getWorkspace()).createWorkspace("second");
        Session second = repository.login(new SimpleCredentials("admin", "admin".toCharArray()), "second");
        try {
            second.getWorkspace().clone("default", "/a", "/a", false);
        } finally {
            second.logout();
        }
        useFailingPersistenceManager();

        restartWithWritesOff();
        FailingTruncatePersistenceManager.fail(FailingTruncatePersistenceManager.Failure.SECOND_TRUNCATE);
        try {
            versionManager().removeAllVersions();
            fail("the second TRUNCATE fails");
        } catch (RepositoryException expected) {
            // the first table is empty
        }

        Node edited = session.getNode("/a");
        edited.setProperty("p", "edited");
        session.save();
        assertNoVersioningProperty(session.getNode("/a"));
    }

    public void testFailedUpdateLeavesNoCleanupInTheSession() throws Exception {
        Node node = addVersionableNode("a");
        node.setProperty("p", "v1");
        Node other = session.getRootNode().addNode("b", "nt:unstructured");
        other.setProperty("q", "v1");
        session.save();

        restartWithWritesOff();
        versionManager().removeAllVersions();

        // a second session changes the same property of /b, so the update of the first session fails
        session.getNode("/a").setProperty("p", "v2");
        session.getNode("/b").setProperty("q", "v2");
        Session writer = login();
        try {
            writer.getNode("/b").setProperty("q", "v3");
            writer.save();
        } finally {
            writer.logout();
        }
        try {
            session.save();
            fail("another session changed /b/q");
        } catch (InvalidItemStateException expected) {
            // the persistence of /b/q fails after the cleanup of /a
        }
        // the cleanup of /a is undone. Upstream Jackrabbit also drops the change of /a/p here,
        // with the writes on too, so the test does not check it.
        node = session.getNode("/a");
        assertTrue(node.hasProperty("jcr:versionHistory"));
        assertTrue(node.hasProperty("jcr:baseVersion"));
        assertFalse(node.isModified());
        assertTrue(session.getNode("/b").getProperty("q").isModified());
    }

    public void testRemovalRefusesAMissingSystemNode() throws Exception {
        addVersionableNode("a");
        restartWithWritesOff();
        BundleDbPersistenceManager pm = (BundleDbPersistenceManager) versionManager().getPersistenceManager();
        ChangeLog changes = new ChangeLog();
        changes.deleted(pm.load(RepositoryImpl.SYSTEM_ROOT_NODE_ID));
        pm.store(changes);

        assertRemovalRefused("jcr:system is missing");
    }

    public void testRemovalRefusesAnotherLocking() throws Exception {
        replaceInConfiguration("<param name=\"schemaObjectPrefix\" value=\"version_\"/>\n        </PersistenceManager>",
                "<param name=\"schemaObjectPrefix\" value=\"version_\"/>\n        </PersistenceManager>\n"
                        + "        <ISMLocking class=\"org.apache.jackrabbit.core.state.FineGrainedISMLocking\"/>");
        restartWithWritesOff();
        assertRemovalRefused("locking");
    }

    public void testRemovalRefusesAnotherPersistenceManager() throws Exception {
        replaceInConfiguration("<PersistenceManager class=\"org.apache.jackrabbit.core.persistence.pool.DerbyPersistenceManager\">\n"
                        + "          <param name=\"url\" value=\"jdbc:derby:${rep.home}/version/db;create=true\"/>\n"
                        + "          <param name=\"schemaObjectPrefix\" value=\"version_\"/>",
                "<PersistenceManager class=\"org.apache.jackrabbit.core.persistence.mem.InMemBundlePersistenceManager\">\n"
                        + "          <param name=\"persistent\" value=\"false\"/>");
        restartWithWritesOff();
        assertRemovalRefused("Unsupported persistence manager");
    }

    public void testPurgeAndRemovalOfAVersionDoNothing() throws Exception {
        Node node = addVersionableNode("a");
        VersionManager vm = session.getWorkspace().getVersionManager();
        vm.checkin(node.getPath());
        vm.checkout(node.getPath());
        vm.checkin(node.getPath());
        NodeId historyId = NodeId.valueOf(vm.getVersionHistory("/a").getIdentifier());

        restartWithWritesOff();
        InternalVersionManager ivm = ((SessionImpl) session).getInternalVersionManager();
        InternalVersionHistory history = ivm.getVersionHistory(historyId);
        Name first = NameFactoryImpl.getInstance().create("", "1.0");
        Name label = NameFactoryImpl.getInstance().create("", "label");

        // the purges of Jahia, through the version manager of the session and of the repository
        InternalXAVersionManager xaVm = (InternalXAVersionManager) ivm;
        assertEquals(0, xaVm.purgeVersions(session, Collections.singletonList(history))[0]);
        assertEquals(0, xaVm.purgeUnusedVersions((SessionImpl) session, Collections.singletonList(
                history.getVersion(first).getId())));
        assertEquals(0, versionManager().purgeVersions(session, Collections.singletonList(history))[1]);
        assertEquals(0, versionManager().purgeUnusedVersions((SessionImpl) session, Collections.singletonList(
                history.getVersion(first).getId())));
        ivm.removeVersion(session, history, first);
        assertNull(ivm.setVersionLabel(session, history, first, label, false));
        ivm.removeVersionHistory(session, history);
        assertNull(ivm.createActivity(session, "activity"));

        Session fresh = login();
        try {
            VersionHistory readable = fresh.getWorkspace().getVersionManager().getVersionHistory("/a");
            // the root version and two versions
            assertEquals(3, readable.getAllVersions().getSize());
            assertFalse(readable.hasVersionLabel("label"));
        } finally {
            fresh.logout();
        }
    }

    public void testWritesStayOffAfterTheRemoval() throws Exception {
        addVersionableNode("a");
        restartWithWritesOff();
        versionManager().removeAllVersions();

        stop();
        System.clearProperty(LegacyVersioning.WRITES_PROPERTY);
        start();
        assertTrue(LegacyVersioning.isDisabled());
        Node node = addVersionableNode("b");
        assertNoVersioningProperty(node);
        assertFalse(session.getNode("/jcr:system/jcr:versionStorage").hasNodes());
    }

    public void testEmptyRecordReadsAsAnUnfinishedRemoval() throws Exception {
        addVersionableNode("a");
        writeRecord("");

        restartWithWritesOff();
        assertTrue(LegacyVersioning.isRemoved());
        assertTrue(versionManager().isRemovalUnfinished());
    }

    public void testTruncatedRecordReadsAsAnUnfinishedRemoval() throws Exception {
        addVersionableNode("a");
        writeRecord("STAR");

        restartWithWritesOff();
        assertTrue(LegacyVersioning.isRemoved());
        assertTrue(versionManager().isRemovalUnfinished());
    }

    public void testFailedSaveLeavesNoCleanupInTheSession() throws Exception {
        Node node = addVersionableNode("a");
        node.setProperty("p", "v1");
        node.addNode("sub", "nt:unstructured");
        session.save();

        restartWithWritesOff();
        versionManager().removeAllVersions();

        // the property of the node is the only change on /a, and the file lacks its mandatory content
        node = session.getNode("/a");
        node.setProperty("p", "v2");
        node.getNode("sub").addNode("f", "nt:file");
        try {
            node.save();
            fail("the file lacks jcr:content");
        } catch (ConstraintViolationException expected) {
            // the validation fails after the cleanup
        }
        assertTrue(node.hasProperty("jcr:versionHistory"));
        assertTrue(node.hasProperty("jcr:baseVersion"));
        assertFalse(node.isModified());
        assertTrue(node.getProperty("p").isModified());

        // the next save cleans the node
        node.getNode("sub/f").remove();
        node.save();
        assertFalse(session.hasPendingChanges());
        assertNoVersioningProperty(node);
        assertEquals("v2", node.getProperty("p").getString());
    }

    private void assertStorageAsItWas() throws Exception {
        assertNull(readRecord());
        assertFalse(LegacyVersioning.isRemoved());
        // a save keeps the versioning properties, and the history stays readable
        Node node = session.getNode("/a");
        node.setProperty("p", "v");
        session.save();
        assertTrue(node.hasProperty("jcr:versionHistory"));
        assertEquals(2, session.getWorkspace().getVersionManager().getVersionHistory("/a").getAllVersions().getSize());
    }

    public void testRemovalRefusesAnEmptyPrefix() throws Exception {
        replaceInConfiguration("<param name=\"schemaObjectPrefix\" value=\"version_\"/>",
                "<param name=\"schemaObjectPrefix\" value=\"\"/>");
        restartWithWritesOff();
        assertRemovalRefused("schemaObjectPrefix");
    }

    public void testRemovalRefusesExternalBinaries() throws Exception {
        replaceInConfiguration("<param name=\"schemaObjectPrefix\" value=\"version_\"/>",
                "<param name=\"schemaObjectPrefix\" value=\"version_\"/>\n"
                        + "          <param name=\"externalBLOBs\" value=\"true\"/>");
        restartWithWritesOff();
        assertRemovalRefused("externalBLOBs");
    }

    public void testUnfinishedRemovalEndsWithANewCall() throws Exception {
        Node node = addVersionableNode("a");
        session.getWorkspace().getVersionManager().checkin(node.getPath());
        // a removal that stopped half way left its record
        writeRecord("STARTED");

        restartWithWritesOff();
        assertTrue(LegacyVersioning.isRemoved());
        assertTrue(versionManager().isRemovalUnfinished());

        versionManager().removeAllVersions();
        assertFalse(versionManager().isRemovalUnfinished());
        assertEquals("COMPLETED", readRecord());
        Session fresh = login();
        try {
            assertFalse(fresh.getNode("/jcr:system/jcr:versionStorage").hasNodes());
        } finally {
            fresh.logout();
        }
    }

    public void testRemoveAllVersionsNeedsTheWritesOff() throws Exception {
        try {
            versionManager().removeAllVersions();
            fail("the removal must be refused while the writes are on");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the writes are on
        }
        assertNull(readRecord());
        assertFalse(LegacyVersioning.isRemoved());
    }

    public void testRemovalRefusesAWorkspaceThatSharesTheTables() throws Exception {
        // the default configuration gives this workspace the prefix of the version storage
        session.getWorkspace().createWorkspace("version");
        addVersionableNode("a");

        restartWithWritesOff();
        try {
            versionManager().removeAllVersions();
            fail("the removal must be refused when a workspace uses the prefix of the version storage");
        } catch (RepositoryException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("version"));
        }
        assertNull(readRecord());
        assertFalse(LegacyVersioning.isRemoved());
        assertTrue(session.getNode("/jcr:system/jcr:versionStorage").hasNodes());
    }

    public void testRemoveAllContentRefusesTheTablesOfAWorkspace() throws Exception {
        addVersionableNode("a");
        BundleDbPersistenceManager workspacePm =
                (BundleDbPersistenceManager) repository.context.getWorkspaceInfo("default").getPersistenceManager();
        try {
            workspacePm.removeAllContent();
            fail("the TRUNCATE must be refused on the tables of a workspace");
        } catch (BundleDbPersistenceManager.NothingRemovedException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("the root node of a workspace"));
        }
        Session fresh = login();
        try {
            assertTrue(fresh.nodeExists("/a"));
        } finally {
            fresh.logout();
        }
    }

    public void testResidualReferenceKeepsItsIntegrity() throws Exception {
        session.getRootNode().addNode("target", "nt:unstructured").addMixin("mix:referenceable");
        session.save();

        restartWithWritesOff();

        // a REFERENCE that shares its name with a versioning property, on a node that is not versionable
        for (String name : new String[] {"jcr:configuration", "jcr:activity"}) {
            Node data = session.getRootNode().addNode("data", "nt:unstructured");
            data.setProperty(name, session.getNode("/target"));
            session.save();
            session.getNode("/target").remove();
            try {
                session.save();
                fail("the node that " + name + " references must not be removable");
            } catch (ReferentialIntegrityException expected) {
                session.refresh(false);
            }
            session.getNode("/data").remove();
            session.save();
        }

        // the target and its REFERENCE in one save, and a REFERENCE to no item
        Node created = session.getRootNode().addNode("created", "nt:unstructured");
        created.addMixin("mix:referenceable");
        session.getRootNode().addNode("data", "nt:unstructured").setProperty("jcr:activity", created);
        session.save();
        session.getNode("/created").remove();
        try {
            session.save();
            fail("the node that jcr:activity references in the same save must not be removable");
        } catch (ReferentialIntegrityException expected) {
            session.refresh(false);
        }
        session.getNode("/data").setProperty("jcr:predecessors", new Value[] {session.getValueFactory()
                .createValue(UUID.randomUUID().toString(), PropertyType.REFERENCE)});
        try {
            session.save();
            fail("a REFERENCE to no item must be refused");
        } catch (ReferentialIntegrityException expected) {
            session.refresh(false);
        }
    }

    public void testNewNodeOfAVersionableTypeGetsNoVersioningProperty() throws Exception {
        session.getWorkspace().getNamespaceRegistry().registerNamespace("lvt", "http://www.jahia.org/test/lvt");
        NodeTypeManager ntm = session.getWorkspace().getNodeTypeManager();
        NodeTypeTemplate type = ntm.createNodeTypeTemplate();
        type.setName("lvt:versionable");
        type.setDeclaredSuperTypeNames(new String[] {"nt:unstructured", "mix:versionable"});
        ntm.registerNodeType(type, false);
        restartWithWritesOff();

        Node created = session.getRootNode().addNode("created", "lvt:versionable");
        Node retyped = session.getRootNode().addNode("retyped", "nt:unstructured");
        Node mixins = session.getRootNode().addNode("mixins", "nt:unstructured");
        // setMixins needs a stored node that has a mixin already
        mixins.addMixin("mix:referenceable");
        session.save();
        ((NodeImpl) mixins).setMixins(new String[] {"mix:referenceable", "mix:versionable"});
        retyped.setPrimaryType("lvt:versionable");
        assertFalse(retyped.hasProperty("jcr:isCheckedOut"));

        assertFalse(created.hasProperty("jcr:isCheckedOut"));
        assertFalse(mixins.hasProperty("jcr:isCheckedOut"));
        session.save();
        assertNoVersioningProperty(created);
        assertNoVersioningProperty(mixins);
    }

    public void testNodeSaveCleansTheNodeAfterTheRemoval() throws Exception {
        Node node = addVersionableNode("a");
        node.setProperty("p", "v1");
        session.save();

        restartWithWritesOff();
        versionManager().removeAllVersions();

        // an edit of an existing property, saved through the node itself
        node = session.getNode("/a");
        node.setProperty("p", "v2");
        node.save();
        assertFalse(session.hasPendingChanges());
        assertNoVersioningProperty(node);
        Session other = login();
        try {
            assertNoVersioningProperty(other.getNode("/a"));
            assertEquals("v2", other.getNode("/a").getProperty("p").getString());
        } finally {
            other.logout();
        }
    }

    public void testNonVersionableNodeKeepsItsProperties() throws Exception {
        Node node = session.getRootNode().addNode("data", "nt:unstructured");
        node.setProperty("jcr:configuration", "prod");
        session.save();

        restartWithWritesOff();
        versionManager().removeAllVersions();

        node = session.getNode("/data");
        node.setProperty("x", "1");
        session.save();
        assertEquals("prod", node.getProperty("jcr:configuration").getString());
        session.getWorkspace().copy("/data", "/data2");
        assertEquals("prod", session.getNode("/data2").getProperty("jcr:configuration").getString());
    }

    public void testImportCreatesNoVersionHistory() throws Exception {
        restartWithWritesOff();

        String xml = "<imported xmlns:jcr=\"http://www.jcp.org/jcr/1.0\""
                + " jcr:primaryType=\"nt:unstructured\" jcr:mixinTypes=\"mix:versionable\"/>";
        session.getWorkspace().importXML("/", new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)),
                ImportUUIDBehavior.IMPORT_UUID_CREATE_NEW);

        Node imported = session.getNode("/imported");
        // the import creates no versioning property
        assertNoVersioningProperty(imported);
        assertFalse(session.getNode("/jcr:system/jcr:versionStorage").hasNodes());
        imported.setProperty("p", "v");
        session.save();
        assertNoVersioningProperty(imported);
    }

    public void testCloneCarriesNoVersioningProperty() throws Exception {
        addVersionableNode("a");
        session.getWorkspace().createWorkspace("other");

        restartWithWritesOff();

        Session other = repository.login(new SimpleCredentials("admin", "admin".toCharArray()), "other");
        try {
            other.getWorkspace().clone("default", "/a", "/a", false);
            assertNoVersioningProperty(other.getNode("/a"));
        } finally {
            other.logout();
        }
    }

    public void testWorkspaceCopyIntoCheckedInParent() throws Exception {
        Node parent = addVersionableNode("parent");
        session.getRootNode().addNode("source", "nt:unstructured");
        session.save();
        session.getWorkspace().getVersionManager().checkin(parent.getPath());

        restartWithWritesOff();

        session.getWorkspace().copy("/source", "/parent/child");
        assertTrue(session.nodeExists("/parent/child"));
    }

    public void testCheckoutOfAMissingPathThrows() throws Exception {
        restartWithWritesOff();
        try {
            session.getWorkspace().getVersionManager().checkout("/missing");
            fail("checkout must still resolve its path");
        } catch (PathNotFoundException expected) {
            // the path does not exist
        }
    }

    public void testConcurrentSessionsStillMergeAfterTheRemoval() throws Exception {
        Node node = addVersionableNode("a");
        node.setProperty("p", "v1");
        session.save();

        restartWithWritesOff();
        versionManager().removeAllVersions();

        // the second session changes /a and keeps the former list of its property names
        Session other = login();
        try {
            other.getNode("/a").addNode("child", "nt:unstructured");
            // the first session saves /a, and its cleanup removes the versioning properties
            node = session.getNode("/a");
            node.setProperty("p", "v2");
            session.save();
            other.save();
            assertTrue(session.getNode("/a").hasNode("child"));
            assertEquals("v2", other.getNode("/a").getProperty("p").getString());
            assertNoVersioningProperty(other.getNode("/a"));
        } finally {
            other.logout();
        }
    }

    public void testSimpleVersionableNodeKeepsResidualProperties() throws Exception {
        Node node = session.getRootNode().addNode("simple", "nt:unstructured");
        node.addMixin("mix:simpleVersionable");
        node.setProperty("jcr:configuration", "prod");
        session.save();

        restartWithWritesOff();
        versionManager().removeAllVersions();

        node = session.getNode("/simple");
        node.setProperty("x", "1");
        session.save();
        assertEquals("prod", node.getProperty("jcr:configuration").getString());
        assertFalse(node.hasProperty("jcr:isCheckedOut"));
        session.getWorkspace().copy("/simple", "/simple2");
        assertEquals("prod", session.getNode("/simple2").getProperty("jcr:configuration").getString());
    }

    public void testSaveBeforeTheRemovalLeavesTheReferencesOfAVersion() throws Exception {
        Node node = addVersionableNode("a");
        VersionManager vm = session.getWorkspace().getVersionManager();
        vm.checkin(node.getPath());
        vm.checkout(node.getPath());
        NodeId versionId = NodeId.valueOf(vm.getBaseVersion(node.getPath()).getIdentifier());
        PropertyId baseVersion = new PropertyId(((NodeImpl) node).getNodeId(), NameConstants.JCR_BASEVERSION);

        restartWithWritesOff();
        BundleDbPersistenceManager pm = (BundleDbPersistenceManager) versionManager().getPersistenceManager();
        assertTrue(pm.loadReferencesTo(versionId).getReferences().contains(baseVersion));

        node = session.getNode("/a");
        node.setProperty("p", "v");
        session.save();
        assertTrue(node.hasProperty("jcr:baseVersion"));
        assertTrue(pm.loadReferencesTo(versionId).getReferences().contains(baseVersion));
    }

    private void assertRemovalRefused(String reason) throws Exception {
        try {
            versionManager().removeAllVersions();
            fail("the removal must be refused: " + reason);
        } catch (RepositoryException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(reason));
        }
        assertNull(readRecord());
        assertFalse(LegacyVersioning.isRemoved());
    }

    /**
     * Replaces the persistence manager of the version storage with one whose removal fails.
     */
    private void useFailingPersistenceManager() throws Exception {
        replaceInConfiguration("<PersistenceManager class=\"org.apache.jackrabbit.core.persistence.pool.DerbyPersistenceManager\">\n"
                        + "          <param name=\"url\" value=\"jdbc:derby:${rep.home}/version/db;create=true\"/>",
                "<PersistenceManager class=\"org.apache.jackrabbit.core.version.FailingTruncatePersistenceManager\">\n"
                        + "          <param name=\"url\" value=\"jdbc:derby:${rep.home}/version/db;create=true\"/>");
    }

    /**
     * Changes the configuration of the repository, which the next start reads.
     */
    private void replaceInConfiguration(String from, String to) throws Exception {
        stop();
        File config = new File(HOME, "repository.xml");
        String xml = FileUtils.readFileToString(config, StandardCharsets.UTF_8);
        assertTrue("the configuration contains " + from, xml.contains(from));
        FileUtils.writeStringToFile(config, xml.replace(from, to), StandardCharsets.UTF_8);
        start();
    }

    private void start() throws Exception {
        repository = RepositoryImpl.create(RepositoryConfig.install(HOME));
        session = login();
    }

    private void restartWithWritesOff() throws Exception {
        stop();
        System.setProperty(LegacyVersioning.WRITES_PROPERTY, "false");
        start();
    }

    private Session login() throws Exception {
        return repository.login(new SimpleCredentials("admin", "admin".toCharArray()));
    }

    private void stop() {
        if (session != null) {
            session.logout();
            session = null;
        }
        if (repository != null) {
            repository.shutdown();
            repository = null;
        }
    }

    private InternalVersionManagerImpl versionManager() {
        return repository.context.getInternalVersionManager();
    }

    private String readRecord() throws Exception {
        FileSystemResource record = new FileSystemResource(repository.context.getFileSystem(), RECORD);
        if (!record.exists()) {
            return null;
        }
        InputStream in = record.getInputStream();
        try {
            return IOUtils.toString(in, StandardCharsets.US_ASCII);
        } finally {
            in.close();
        }
    }

    private void writeRecord(String state) throws Exception {
        FileSystemResource record = new FileSystemResource(repository.context.getFileSystem(), RECORD);
        record.makeParentDirs();
        OutputStream out = record.getOutputStream();
        try {
            out.write(state.getBytes(StandardCharsets.US_ASCII));
        } finally {
            out.close();
        }
    }

    private Node addVersionableNode(String name) throws Exception {
        Node node = session.getRootNode().addNode(name, "nt:unstructured");
        node.addMixin("mix:versionable");
        session.save();
        return node;
    }

    private Node addSimpleVersionableNode(String name) throws Exception {
        Node node = session.getRootNode().addNode(name, "nt:unstructured");
        node.addMixin("mix:simpleVersionable");
        session.save();
        return node;
    }

    private static void assertNoVersioningProperty(Node node) throws Exception {
        for (String name : VERSIONING_PROPERTIES) {
            assertFalse(node.getPath() + " keeps " + name, node.hasProperty(name));
        }
    }
}
