package org.apache.jackrabbit.core;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;

import java.util.UUID;
import javax.jcr.PropertyType;
import javax.jcr.Value;
import javax.jcr.nodetype.NodeTypeTemplate;
import javax.jcr.nodetype.NodeTypeManager;
import javax.jcr.ReferentialIntegrityException;
import javax.jcr.ImportUUIDBehavior;
import javax.jcr.Node;
import javax.jcr.PathNotFoundException;
import javax.jcr.Session;
import javax.jcr.SimpleCredentials;
import javax.jcr.UnsupportedRepositoryOperationException;
import javax.jcr.version.Version;
import javax.jcr.version.VersionHistory;
import javax.jcr.version.VersionManager;

import junit.framework.TestCase;

import org.apache.commons.io.FileUtils;
import org.apache.jackrabbit.core.config.RepositoryConfig;
import org.apache.jackrabbit.spi.commons.name.NameConstants;
import org.apache.jackrabbit.core.persistence.pool.BundleDbPersistenceManager;
import org.apache.jackrabbit.core.id.PropertyId;
import org.apache.jackrabbit.core.id.NodeId;
import org.apache.jackrabbit.core.persistence.IterablePersistenceManager;
import org.apache.jackrabbit.core.version.InternalVersionManagerImpl;
import org.apache.jackrabbit.core.version.LegacyVersioning;
import org.apache.jackrabbit.core.version.VersionHistoryImpl;

/**
 * Tests the Jahia switch that disables the JCR versioning, on a repository of its own. The switch
 * is global to the JVM, and the other tests of the suite share one repository.
 */
public class LegacyVersioningTest extends TestCase {

    private static final File HOME = new File("target", "LegacyVersioningTest");

    private static final String[] VERSIONING_PROPERTIES = {
            "jcr:versionHistory", "jcr:baseVersion", "jcr:predecessors", "jcr:isCheckedOut",
            "jcr:mergeFailed", "jcr:activity", "jcr:configuration"};

    private RepositoryImpl repository;

    private Session session;

    protected void setUp() throws Exception {
        super.setUp();
        resetSwitch();
        FileUtils.deleteDirectory(HOME);
        start();
    }

    protected void tearDown() throws Exception {
        try {
            stop();
        } finally {
            resetSwitch();
            FileUtils.deleteDirectory(HOME);
            super.tearDown();
        }
    }

    public void testSaveCreatesNoVersionHistory() throws Exception {
        versionManager().disableVersioning();

        Node node = addVersionableNode("a");

        assertNoVersioningProperty(node);
        assertTrue(node.isCheckedOut());
        assertFalse(session.getNode("/jcr:system/jcr:versionStorage").hasNodes());
    }

    public void testNewNodeGetsNoVersioningPropertyBeforeTheSave() throws Exception {
        versionManager().disableVersioning();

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

    public void testCheckedInNodeAcceptsWrite() throws Exception {
        Node node = addVersionableNode("a");
        node.setProperty("p", "v1");
        session.save();
        session.getWorkspace().getVersionManager().checkin(node.getPath());
        assertFalse(node.isCheckedOut());

        versionManager().disableVersioning();

        assertTrue(node.isCheckedOut());
        // an edit of an existing property leaves the node state clean, and the save must still
        // remove the versioning properties of that node
        node.setProperty("p", "v2");
        session.save();
        assertEquals("v2", node.getProperty("p").getString());
        assertNoVersioningProperty(node);
    }

    public void testVersionApiIsRefused() throws Exception {
        Node node = addVersionableNode("a");
        VersionManager vm = session.getWorkspace().getVersionManager();

        versionManager().disableVersioning();

        try {
            vm.checkin(node.getPath());
            fail("checkin must be refused once the versioning is disabled");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the version API refuses
        }
        try {
            vm.getVersionHistory(node.getPath());
            fail("getVersionHistory must be refused once the versioning is disabled");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the version API refuses
        }
        // checkout does nothing, because every node counts as checked out
        vm.checkout(node.getPath());
    }

    public void testCopyCarriesNoVersioningProperty() throws Exception {
        addVersionableNode("a");

        versionManager().disableVersioning();

        session.getWorkspace().copy("/a", "/b");
        Node copy = session.getNode("/b");
        assertNoVersioningProperty(copy);
    }

    public void testRemoveAllVersions() throws Exception {
        Node node = addVersionableNode("a");
        VersionManager vm = session.getWorkspace().getVersionManager();
        for (int i = 0; i < 3; i++) {
            vm.checkin(node.getPath());
            vm.checkout(node.getPath());
        }
        assertTrue(session.getNode("/jcr:system/jcr:versionStorage").hasNodes());

        InternalVersionManagerImpl ivm = versionManager();
        ivm.disableVersioning();
        ivm.removeAllVersions();

        // a session opened before the removal keeps the item states it cached, so a new session reads
        Session fresh = repository.login(new SimpleCredentials("admin", "admin".toCharArray()));
        try {
            assertFalse(fresh.getNode("/jcr:system/jcr:versionStorage").hasNodes());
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
        // the record of the switch survives the removal and the next startup
        assertTrue(ivm.getPersistenceManager().exists(
                new PropertyId(RepositoryImpl.VERSION_STORAGE_NODE_ID, LegacyVersioning.MARKER)));

        // the node that pointed to the removed history accepts a write, which cleans it
        node.setProperty("p", "v");
        session.save();
        assertNoVersioningProperty(node);

        stop();
        resetSwitch();
        start();
        assertTrue(LegacyVersioning.isDisabled());
    }

    public void testResidualReferenceKeepsItsIntegrity() throws Exception {
        session.getRootNode().addNode("target", "nt:unstructured").addMixin("mix:referenceable");
        session.save();

        versionManager().disableVersioning();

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
        versionManager().disableVersioning();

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

    public void testRemoveAllVersionsNeedsTheSwitch() throws Exception {
        try {
            versionManager().removeAllVersions();
            fail("the removal must be refused while the versioning is enabled");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the switch is still on
        }
    }

    public void testSwitchSurvivesARestart() throws Exception {
        versionManager().disableVersioning();
        assertTrue(LegacyVersioning.isDisabled());

        stop();
        resetSwitch();
        assertFalse(LegacyVersioning.isDisabled());
        start();

        assertTrue(LegacyVersioning.isDisabled());
        Node node = addVersionableNode("a");
        assertNoVersioningProperty(node);
    }

    public void testNodeSaveCleansTheNode() throws Exception {
        Node node = addVersionableNode("a");
        node.setProperty("p", "v1");
        session.save();

        versionManager().disableVersioning();

        // an edit of an existing property, saved through the node itself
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

        versionManager().disableVersioning();

        node.setProperty("x", "1");
        session.save();
        assertEquals("prod", node.getProperty("jcr:configuration").getString());
        session.getWorkspace().copy("/data", "/data2");
        assertEquals("prod", session.getNode("/data2").getProperty("jcr:configuration").getString());
    }

    public void testImportCreatesNoVersionHistory() throws Exception {
        versionManager().disableVersioning();

        String xml = "<imported xmlns:jcr=\"http://www.jcp.org/jcr/1.0\""
                + " jcr:primaryType=\"nt:unstructured\" jcr:mixinTypes=\"mix:versionable\"/>";
        session.getWorkspace().importXML("/", new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)),
                ImportUUIDBehavior.IMPORT_UUID_CREATE_NEW);

        Node imported = session.getNode("/imported");
        // the import creates no versioning property
        assertFalse(imported.hasProperty("jcr:isCheckedOut"));
        assertFalse(imported.hasProperty("jcr:versionHistory"));
        assertFalse(imported.hasProperty("jcr:baseVersion"));
        assertFalse(imported.hasProperty("jcr:predecessors"));
        assertFalse(session.getNode("/jcr:system/jcr:versionStorage").hasNodes());
        imported.setProperty("p", "v");
        session.save();
        assertNoVersioningProperty(imported);
    }

    public void testCloneCarriesNoVersioningProperty() throws Exception {
        addVersionableNode("a");
        session.getWorkspace().createWorkspace("other");

        versionManager().disableVersioning();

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

        versionManager().disableVersioning();

        session.getWorkspace().copy("/source", "/parent/child");
        assertTrue(session.nodeExists("/parent/child"));
    }

    public void testHistoryWritesAreRefused() throws Exception {
        Node node = addVersionableNode("a");
        VersionManager vm = session.getWorkspace().getVersionManager();
        Version version = vm.checkin(node.getPath());
        vm.checkout(node.getPath());
        VersionHistory history = vm.getVersionHistory(node.getPath());

        versionManager().disableVersioning();

        try {
            history.addVersionLabel(version.getName(), "label", false);
            fail("addVersionLabel must be refused once the versioning is disabled");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the version history refuses
        }
        try {
            history.removeVersion(version.getName());
            fail("removeVersion must be refused once the versioning is disabled");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the version history refuses
        }
        try {
            vm.createActivity("activity");
            fail("createActivity must be refused once the versioning is disabled");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the version manager refuses
        }
        try {
            vm.createConfiguration(node.getPath());
            fail("createConfiguration must be refused once the versioning is disabled");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the version manager refuses
        }
    }

    public void testCheckoutOfAMissingPathThrows() throws Exception {
        versionManager().disableVersioning();
        try {
            session.getWorkspace().getVersionManager().checkout("/missing");
            fail("checkout must still resolve its path");
        } catch (PathNotFoundException expected) {
            // the path does not exist
        }
    }

    public void testRecordOfTheSwitchIsReadable() throws Exception {
        versionManager().disableVersioning();
        Session fresh = login();
        try {
            Node storage = fresh.getNode("/jcr:system/jcr:versionStorage");
            assertTrue(storage.getProperty("rep:legacyVersioningDisabled").getBoolean());
            assertEquals(2, storage.getProperties().getSize());
        } finally {
            fresh.logout();
        }
    }

    public void testConcurrentSessionsStillMerge() throws Exception {
        Node node = addVersionableNode("a");
        node.setProperty("p", "v1");
        session.save();

        versionManager().disableVersioning();

        // the second session changes /a and keeps the former list of its property names
        Session other = login();
        try {
            other.getNode("/a").addNode("child", "nt:unstructured");
            // the first session saves /a, and its cleanup removes the versioning properties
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

        versionManager().disableVersioning();

        node.setProperty("x", "1");
        session.save();
        assertEquals("prod", node.getProperty("jcr:configuration").getString());
        assertFalse(node.hasProperty("jcr:isCheckedOut"));
        session.getWorkspace().copy("/simple", "/simple2");
        assertEquals("prod", session.getNode("/simple2").getProperty("jcr:configuration").getString());
    }

    public void testEveryGuardedCallIsRefused() throws Exception {
        final Node node = addVersionableNode("a");
        final VersionManager vm = session.getWorkspace().getVersionManager();
        final Version version = vm.checkin(node.getPath());
        vm.checkout(node.getPath());
        final VersionHistory history = vm.getVersionHistory(node.getPath());
        history.addVersionLabel(version.getName(), "label", false);
        final Node activity = vm.createActivity("activity");

        versionManager().disableVersioning();

        final String path = node.getPath();
        assertRefused("checkin", new Call() { public void run() throws Exception { vm.checkin(path); } });
        assertRefused("checkpoint", new Call() { public void run() throws Exception { vm.checkpoint(path); } });
        assertRefused("getBaseVersion", new Call() { public void run() throws Exception { vm.getBaseVersion(path); } });
        assertRefused("restore", new Call() { public void run() throws Exception { vm.restore(path, version.getName(), true); } });
        assertRefused("restoreByLabel", new Call() { public void run() throws Exception { vm.restoreByLabel(path, "label", true); } });
        assertRefused("node restore", new Call() { public void run() throws Exception { node.restore(version, true); } });
        assertRefused("merge", new Call() { public void run() throws Exception { vm.merge(path, "default", true); } });
        assertRefused("doneMerge", new Call() { public void run() throws Exception { vm.doneMerge(path, version); } });
        assertRefused("cancelMerge", new Call() { public void run() throws Exception { vm.cancelMerge(path, version); } });
        assertRefused("update", new Call() { public void run() throws Exception { node.update("default"); } });
        assertRefused("removeActivity", new Call() { public void run() throws Exception { vm.removeActivity(activity); } });
        assertRefused("activity merge", new Call() { public void run() throws Exception { vm.merge(activity); } });
        assertRefused("removeVersionLabel", new Call() { public void run() throws Exception { history.removeVersionLabel("label"); } });
        assertRefused("removeVersionHistory", new Call() { public void run() throws Exception { ((VersionHistoryImpl) history).removeVersionHistory(); } });
    }

    public void testCleanupLeavesTheReferencesOfAVersion() throws Exception {
        Node node = addVersionableNode("a");
        VersionManager vm = session.getWorkspace().getVersionManager();
        vm.checkin(node.getPath());
        vm.checkout(node.getPath());
        NodeId versionId = NodeId.valueOf(vm.getBaseVersion(node.getPath()).getIdentifier());
        PropertyId baseVersion = new PropertyId(((NodeImpl) node).getNodeId(), NameConstants.JCR_BASEVERSION);
        BundleDbPersistenceManager pm = (BundleDbPersistenceManager) versionManager().getPersistenceManager();
        assertTrue(pm.loadReferencesTo(versionId).getReferences().contains(baseVersion));

        versionManager().disableVersioning();

        // the save removes jcr:baseVersion, and leaves the references of the version untouched
        node.setProperty("p", "v");
        session.save();
        assertNoVersioningProperty(node);
        assertTrue(pm.loadReferencesTo(versionId).getReferences().contains(baseVersion));
    }

    private interface Call {
        void run() throws Exception;
    }

    private static void assertRefused(String name, Call call) throws Exception {
        try {
            call.run();
            fail(name + " must be refused once the versioning is disabled");
        } catch (UnsupportedRepositoryOperationException expected) {
            // the call is refused
        }
    }

    private void start() throws Exception {
        repository = RepositoryImpl.create(RepositoryConfig.install(HOME));
        session = login();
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

    private Node addVersionableNode(String name) throws Exception {
        Node node = session.getRootNode().addNode(name, "nt:unstructured");
        node.addMixin("mix:versionable");
        session.save();
        return node;
    }

    private static void assertNoVersioningProperty(Node node) throws Exception {
        for (String name : VERSIONING_PROPERTIES) {
            assertFalse(node.getPath() + " keeps " + name, node.hasProperty(name));
        }
    }

    /**
     * Turns the switch on again. Only a test does that: the switch goes one way in production.
     */
    private static void resetSwitch() throws Exception {
        Field field = LegacyVersioning.class.getDeclaredField("disabled");
        field.setAccessible(true);
        field.setBoolean(null, false);
    }
}
