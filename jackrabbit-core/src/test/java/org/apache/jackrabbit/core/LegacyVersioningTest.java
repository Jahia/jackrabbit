/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.jackrabbit.core;

import java.io.File;
import java.lang.reflect.Field;

import javax.jcr.Node;
import javax.jcr.Session;
import javax.jcr.SimpleCredentials;
import javax.jcr.UnsupportedRepositoryOperationException;
import javax.jcr.version.VersionManager;

import junit.framework.TestCase;

import org.apache.commons.io.FileUtils;
import org.apache.jackrabbit.core.config.RepositoryConfig;
import org.apache.jackrabbit.core.persistence.IterablePersistenceManager;
import org.apache.jackrabbit.core.version.InternalVersionManagerImpl;
import org.apache.jackrabbit.core.version.LegacyVersioning;

/**
 * Tests the Jahia switch that disables the JCR versioning, on a repository of its own: the switch
 * is global to the JVM, and the other tests of the suite share one repository.
 */
public class LegacyVersioningTest extends TestCase {

    private static final File HOME = new File("target", "LegacyVersioningTest");

    private static final String[] VERSIONING_PROPERTIES = {
            "jcr:versionHistory", "jcr:baseVersion", "jcr:predecessors", "jcr:isCheckedOut"};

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
        // the root of the version storage and the root of the activities remain
        IterablePersistenceManager pm = (IterablePersistenceManager) ivm.getPersistenceManager();
        assertEquals(2, pm.getAllNodeIds(null, 0).size());

        // the node that pointed to the removed history accepts a write, which cleans it
        node.setProperty("p", "v");
        session.save();
        assertNoVersioningProperty(node);
    }

    public void testRemoveAllVersionsNeedsTheSwitch() throws Exception {
        try {
            versionManager().removeAllVersions();
            fail("the removal must be refused while the versioning is enabled");
        } catch (IllegalStateException expected) {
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

    private void start() throws Exception {
        repository = RepositoryImpl.create(RepositoryConfig.install(HOME));
        session = repository.login(new SimpleCredentials("admin", "admin".toCharArray()));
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
