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
package org.apache.jackrabbit.core.version;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.jcr.InvalidItemStateException;
import javax.jcr.PropertyType;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.UnsupportedRepositoryOperationException;
import javax.jcr.version.ActivityViolationException;
import javax.jcr.version.VersionException;

import org.apache.commons.collections4.map.AbstractReferenceMap.ReferenceStrength;
import org.apache.commons.collections4.map.ReferenceMap;
import org.apache.jackrabbit.core.RepositoryContext;
import org.apache.jackrabbit.core.SessionImpl;
import org.apache.jackrabbit.core.cluster.UpdateEventChannel;
import org.apache.jackrabbit.core.cluster.UpdateEventListener;
import org.apache.jackrabbit.core.config.WorkspaceConfig;
import org.apache.jackrabbit.core.fs.FileSystem;
import org.apache.jackrabbit.core.id.ItemId;
import org.apache.jackrabbit.core.id.NodeId;
import org.apache.jackrabbit.core.id.NodeIdFactory;
import org.apache.jackrabbit.core.id.PropertyId;
import org.apache.jackrabbit.core.nodetype.NodeTypeRegistry;
import org.apache.jackrabbit.core.observation.DelegatingObservationDispatcher;
import org.apache.jackrabbit.core.observation.EventState;
import org.apache.jackrabbit.core.observation.EventStateCollection;
import org.apache.jackrabbit.core.observation.EventStateCollectionFactory;
import org.apache.jackrabbit.core.persistence.PersistenceManager;
import org.apache.jackrabbit.core.persistence.pool.BundleDbPersistenceManager;
import org.apache.jackrabbit.core.state.ChangeLog;
import org.apache.jackrabbit.core.state.DefaultISMLocking;
import org.apache.jackrabbit.core.state.ISMLocking;
import org.apache.jackrabbit.core.state.ItemState;
import org.apache.jackrabbit.core.state.ItemStateCacheFactory;
import org.apache.jackrabbit.core.state.ItemStateException;
import org.apache.jackrabbit.core.state.ItemStateListener;
import org.apache.jackrabbit.core.state.LocalItemStateManager;
import org.apache.jackrabbit.core.state.NodeReferences;
import org.apache.jackrabbit.core.state.NodeState;
import org.apache.jackrabbit.core.state.PropertyState;
import org.apache.jackrabbit.core.state.SharedItemStateManager;
import org.apache.jackrabbit.core.value.InternalValue;
import org.apache.jackrabbit.core.virtual.VirtualItemStateProvider;
import org.apache.jackrabbit.spi.Name;
import org.apache.jackrabbit.spi.Path;
import org.apache.jackrabbit.spi.PathFactory;
import org.apache.jackrabbit.spi.commons.name.NameConstants;
import org.apache.jackrabbit.spi.commons.name.PathFactoryImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * This Class implements a VersionManager.
 */
public class InternalVersionManagerImpl extends InternalVersionManagerBase
        implements ItemStateListener, UpdateEventListener {

    /**
     * the default logger
     */
    private static Logger log = LoggerFactory.getLogger(InternalVersionManagerImpl.class);

    /**
     * The path of the jcr:system node: /jcr:system
     */
    private static final Path SYSTEM_PATH;

    static {
        PathFactory factory = PathFactoryImpl.getInstance();
        SYSTEM_PATH = factory.getRootPath().resolve(
                factory.createElement(NameConstants.JCR_SYSTEM));
    }

    /**
     * The persistence manager for the versions
     */
    private final PersistenceManager pMgr;

    /**
     * The file system for this version manager
     */
    private final FileSystem fs;

    /**
     * the version state manager for the version storage
     */
    private VersionItemStateManager sharedStateMgr;

    /**
     * the virtual item state provider that exposes the version storage
     */
    private final VersionItemStateProvider versProvider;

    /**
     * the dynamic event state collection factory
     */
    private final DynamicESCFactory escFactory;

    /**
     * Persistent root node of the version histories.
     */
    private volatile NodeStateEx historyRoot;

    /**
     * Persistent root node of the activities.
     */
    private volatile NodeStateEx activitiesRoot;

    /**
     * The node id of jcr:system, the parent of the version storage.
     */
    private final NodeId systemId;

    /**
     * The item state locking of the version storage.
     */
    private final ISMLocking ismLocking;

    /**
     * The repository, which names the configuration of each workspace, or null when the caller
     * gave none. The removal of the version storage needs it.
     */
    private final RepositoryContext repositoryContext;

    /**
     * The record of the removal of the version storage, or null without a repository.
     */
    private final VersionStorageRemovalRecord removalRecord;

    /**
     * True once no cache of this version manager can contain a version that a removal deleted.
     */
    private volatile boolean removalFollowed;

    /**
     * Map of returned items. this is kept for invalidating
     */
    private final Map<ItemId, InternalVersionItem> versionItems =
            new ReferenceMap<>(ReferenceStrength.HARD, ReferenceStrength.WEAK);

    /**
     * Creates a new internal version manager that cannot remove the version storage.
     *
     * @param pMgr underlying persistence manager
     * @param fs workspace file system
     * @param ntReg node type registry
     * @param obsMgr observation manager
     * @param systemId node id of the version storage parent (i.e. jcr:system)
     * @param historiesId node id of the version storage (i.e. jcr:versionStorage)
     * @param activitiesId node id of the activities storage (i.e. jcr:activities)
     * @param cacheFactory item state cache factory
     * @param ismLocking workspace item state locking
     * @throws RepositoryException if an error occurs
     */
    public InternalVersionManagerImpl(PersistenceManager pMgr, FileSystem fs,
                              NodeTypeRegistry ntReg,
                              DelegatingObservationDispatcher obsMgr,
                              NodeId systemId,
                              NodeId historiesId,
                              NodeId activitiesId,
                              ItemStateCacheFactory cacheFactory,
                              ISMLocking ismLocking,
                              NodeIdFactory nodeIdFactory) throws RepositoryException {
        this(pMgr, fs, ntReg, obsMgr, systemId, historiesId, activitiesId, cacheFactory, ismLocking, nodeIdFactory,
                null);
    }

    /**
     * Creates a new internal version manager.
     *
     * @param pMgr underlying persistence manager
     * @param fs workspace file system
     * @param ntReg node type registry
     * @param obsMgr observation manager
     * @param systemId node id of the version storage parent (i.e. jcr:system)
     * @param historiesId node id of the version storage (i.e. jcr:versionStorage)
     * @param activitiesId node id of the activities storage (i.e. jcr:activities)
     * @param cacheFactory item state cache factory
     * @param ismLocking workspace item state locking
     * @param repositoryContext the repository, whose file system keeps the record of the removal of
     *                          the version storage, or null
     * @throws RepositoryException if an error occurs
     */
    public InternalVersionManagerImpl(PersistenceManager pMgr, FileSystem fs,
                              NodeTypeRegistry ntReg,
                              DelegatingObservationDispatcher obsMgr,
                              NodeId systemId,
                              NodeId historiesId,
                              NodeId activitiesId,
                              ItemStateCacheFactory cacheFactory,
                              ISMLocking ismLocking,
                              NodeIdFactory nodeIdFactory,
                              RepositoryContext repositoryContext) throws RepositoryException {
        super(ntReg, historiesId, activitiesId, nodeIdFactory);
        try {
            this.pMgr = pMgr;
            this.fs = fs;
            this.escFactory = new DynamicESCFactory(obsMgr);
            this.repositoryContext = repositoryContext;
            this.removalRecord = repositoryContext == null
                    ? null : new VersionStorageRemovalRecord(repositoryContext.getFileSystem());
            // before the first read of the version storage, so a removal that ends after this line
            // leaves removalFollowed to false
            VersionStorageRemovalRecord.State recorded = readRemovalRecord();
            removalFollowed = recorded == VersionStorageRemovalRecord.State.COMPLETED
                    || recorded == VersionStorageRemovalRecord.State.NONE && recordNewRepository();

            this.systemId = systemId;
            createRootsIfMissing();

            this.ismLocking = ismLocking;
            sharedStateMgr = createItemStateManager(pMgr, systemId, ntReg, cacheFactory, ismLocking, nodeIdFactory);

            stateMgr = LocalItemStateManager.createInstance(sharedStateMgr, escFactory, cacheFactory);
            stateMgr.addListener(this);

            loadRoots();

            // create the virtual item state provider
            versProvider = new VersionItemStateProvider(historiesId, activitiesId, sharedStateMgr);

            // at the end, so a failed construction leaves the state as it was, and a removal that
            // started during the construction counts
            LegacyVersioning.configure(this, readRemovalRecord() != VersionStorageRemovalRecord.State.NONE);
        } catch (ItemStateException e) {
            throw new RepositoryException(e);
        }
    }

    /**
     * Records the removal as ended when this start creates the repository in a cluster, with the
     * writes of the JCR versioning off. No version exists and none can come, so no cluster node has a
     * removal to follow. A repository with no cluster follows nothing, so it gets no record.
     *
     * @return true when the method wrote the record
     */
    private boolean recordNewRepository() throws RepositoryException, ItemStateException {
        if (repositoryContext == null || !repositoryContext.isNewRepository()
                || repositoryContext.getClusterNode() == null || !LegacyVersioning.isTurnedOff()
                || pMgr.exists(historiesId)) {
            return false;
        }
        removalRecord.write(VersionStorageRemovalRecord.State.COMPLETED);
        log.info("The repository is new and writes no version, so its version storage counts as removed");
        return true;
    }

    private VersionStorageRemovalRecord.State readRemovalRecord() throws RepositoryException {
        return removalRecord == null ? VersionStorageRemovalRecord.State.NONE : removalRecord.read();
    }

    /**
     * Stores the roots of the version storage and of the activities directly into the
     * persistence manager, when they do not exist.
     */
    private void createRootsIfMissing() throws ItemStateException {
        createRootIfMissing(historiesId, NameConstants.REP_VERSIONSTORAGE);
        createRootIfMissing(activitiesId, NameConstants.REP_ACTIVITIES);
    }

    private void createRootIfMissing(NodeId id, Name nodeTypeName) throws ItemStateException {
        if (!pMgr.exists(id)) {
            NodeState root = pMgr.createNew(id);
            root.setParentId(systemId);
            root.setNodeTypeName(nodeTypeName);
            PropertyState pt = pMgr.createNew(new PropertyId(id, NameConstants.JCR_PRIMARYTYPE));
            pt.setMultiValued(false);
            pt.setType(PropertyType.NAME);
            pt.setValues(new InternalValue[]{InternalValue.create(nodeTypeName)});
            root.addPropertyName(pt.getName());
            ChangeLog cl = new ChangeLog();
            cl.added(root);
            cl.added(pt);
            pMgr.store(cl);
        }
    }

    /**
     * Empties the caches of this version manager that lie above the shared item state manager,
     * then loads the roots again.
     */
    private void reloadAfterChange() throws RepositoryException {
        synchronized (versionItems) {
            versionItems.clear();
        }
        stateMgr.evictAllItemStates();
        // This method empties the provider outside the lock of the shared item state manager. A
        // reader takes the monitor of the provider, then waits for that lock.
        versProvider.evictAll();
        try {
            loadRoots();
        } catch (ItemStateException e) {
            throw new RepositoryException("Unable to load the roots of the version storage", e);
        }
    }

    private void loadRoots() throws ItemStateException {
        NodeState nodeState = (NodeState) stateMgr.getItemState(historiesId);
        historyRoot = new NodeStateEx(stateMgr, ntReg, nodeState, NameConstants.JCR_VERSIONSTORAGE);

        nodeState = (NodeState) stateMgr.getItemState(activitiesId);
        activitiesRoot = new NodeStateEx(stateMgr, ntReg, nodeState, NameConstants.JCR_ACTIVITIES);
    }

    /**
     * Returns true when a removal of the version storage started and did not end, in this JVM or
     * before a restart. A new call of {@link #removeAllVersions()} ends it. When an {@link Error}
     * stopped the removal after the TRUNCATE of the BUNDLE table, the new call runs after a restart.
     *
     * @return true when the record of the removal says that it started and did not end
     * @throws RepositoryException if the record cannot be read
     */
    public boolean isRemovalUnfinished() throws RepositoryException {
        return readRemovalRecord() == VersionStorageRemovalRecord.State.STARTED;
    }

    /**
     * Removes every version history, every version and every activity of the repository, at the
     * level of the persistence manager. The writes of the JCR versioning must be off, so no writer
     * of the version storage remains.
     * <p>
     * Before the first change, the method records in the file system of the repository that the
     * removal started, so a restart reads the version storage as removed. A first removal removes
     * the record and leaves the storage readable when no row is gone: it fails before the TRUNCATE
     * step starts, the persistence manager refuses the tables or is closed, or its first TRUNCATE
     * removes nothing. Any other failure keeps the record, a
     * runtime exception or an {@link Error} of the TRUNCATE step included. The version storage then
     * counts as removed, and a new call ends the removal. An {@link Error} of the TRUNCATE step also
     * skips the restore of <code>jcr:system</code>. The step empties REFS, then BUNDLE, then BINVAL,
     * and <code>jcr:system</code> is a row of BUNDLE. After an {@link Error} that follows the
     * TRUNCATE of BUNDLE, a new call refuses until a restart creates <code>jcr:system</code> again.
     * <p>
     * A record that the method wrote and cannot remove stays, and the version storage counts as
     * removed, as it would after a restart. On a first removal, a failed write of the record whose
     * clear also fails leaves this JVM reading the storage, because no row was removed. The next
     * start reads any record that the write left as an unfinished removal. A failed write over the
     * record of a former removal leaves a record that reads as STARTED. The version storage then
     * counts as removed, and a new call ends the removal.
     * <p>
     * The removal writes no cluster journal record, fires no observation event and updates no
     * search index. It empties the caches of the version storage on this cluster node only, and
     * {@link #followRemoval()} empties them on each other one. A session opened before the removal
     * keeps the item states it cached until it logs out.
     *
     * @throws UnsupportedRepositoryOperationException if the writes of the JCR versioning are on
     * @throws RepositoryException if the configuration does not allow the removal, or if it fails
     */
    public void removeAllVersions() throws RepositoryException {
        if (!LegacyVersioning.isDisabled()) {
            throw new UnsupportedRepositoryOperationException("The writes of the JCR versioning must be disabled first: set "
                    + LegacyVersioning.WRITES_PROPERTY + " to false");
        }
        final BundleDbPersistenceManager bundlePm = checkRemovable();
        VersioningLock.WriteLock lock = acquireWriteLock();
        try {
            boolean systemExists;
            try {
                systemExists = pMgr.exists(systemId);
            } catch (ItemStateException e) {
                throw new RepositoryException("Unable to read jcr:system in the version storage", e);
            }
            if (!systemExists) {
                // a former removal failed after the TRUNCATE, and could not store jcr:system again.
                // The startup creates it again.
                throw new RepositoryException("jcr:system is missing from the version storage: restart the "
                        + "repository, then remove the versions again");
            }
            // the record comes first: a removal that stops half way leaves a removed version storage
            VersionStorageRemovalRecord.State before = removalRecord.read();
            AtomicBoolean changed = new AtomicBoolean();
            boolean recordWritten = false;
            try {
                // a failed write can leave an empty record. On a first removal, the catch clears
                // it, as it clears the record after any failure before the TRUNCATE
                removalRecord.write(VersionStorageRemovalRecord.State.STARTED);
                recordWritten = true;
                removeAllContentLocked(bundlePm, changed);
            } catch (RepositoryException | RuntimeException | Error e) {
                if (before == VersionStorageRemovalRecord.State.NONE && !changed.get()) {
                    // every row remains, so the version storage is as it was
                    try {
                        removalRecord.clear();
                    } catch (RepositoryException | RuntimeException clearFailure) {
                        e.addSuppressed(clearFailure);
                        if (recordWritten) {
                            // the record stays, so this JVM reads the storage as a restart would
                            LegacyVersioning.markRemoved();
                        }
                    }
                } else {
                    LegacyVersioning.markRemoved();
                }
                throw e;
            }
            LegacyVersioning.markRemoved();
            removalRecord.write(VersionStorageRemovalRecord.State.COMPLETED);
            removalFollowed = true;
        } finally {
            lock.release();
        }
    }

    /**
     * Follows a removal of the version storage that another cluster node ran. The cluster node calls
     * this method after each periodic sync, because the removal writes no cluster journal record.
     * <p>
     * Once the record says that the removal ended, the method empties the caches of the version
     * storage, and the version storage counts as removed. A failure leaves the work to the next call.
     * When this version manager started during a removal that then changed nothing, the record is
     * gone, and the version storage no longer counts as removed. Until that call, a save removes the
     * versioning properties of the nodes it writes. While a removal runs, the method changes nothing.
     * A removal that fails after its first change leaves the record as it is, so the method also
     * changes nothing until a later removal ends.
     * <p>
     * The writes of the JCR versioning must be off on each cluster node before the removal, as
     * {@link #removeAllVersions()} requires on its own node. A write that runs beside this method can
     * otherwise store a version in the empty storage.
     * <p>
     * The method reads the record until the removal ended, and reads nothing after that. A stopped
     * cluster node follows nothing until its next start.
     *
     * @throws RepositoryException if the record cannot be read, or if the caches cannot be emptied
     */
    public void followRemoval() throws RepositoryException {
        if (removalRecord == null || removalFollowed || !LegacyVersioning.isOwner(this)) {
            return;
        }
        VersionStorageRemovalRecord.State recorded = removalRecord.read();
        boolean ended = recorded == VersionStorageRemovalRecord.State.COMPLETED;
        boolean cancelled = recorded == VersionStorageRemovalRecord.State.NONE && LegacyVersioning.isRemoved();
        if (!ended && !cancelled) {
            return;
        }
        VersioningLock.WriteLock lock = acquireWriteLock();
        try {
            // a removal of this JVM can run between the first read and the lock
            if (removalFollowed) {
                return;
            }
            if (ended) {
                evictRemovedVersions();
                LegacyVersioning.follow(this, true);
                removalFollowed = true;
                log.info("Another cluster node removed every version of the version storage");
            } else if (removalRecord.read() == VersionStorageRemovalRecord.State.NONE) {
                LegacyVersioning.follow(this, false);
                log.info("The removal of the version storage changed nothing, so the versions are readable again");
            }
        } finally {
            lock.release();
        }
    }

    /**
     * Empties every cache of the version storage under the write lock of the versioning, which the
     * caller holds.
     */
    private void evictRemovedVersions() throws RepositoryException {
        try {
            sharedStateMgr.changeVersionStorage(new SharedItemStateManager.Change() {
                public void run() {
                    // only this class of persistence manager supports a removal
                    if (pMgr instanceof BundleDbPersistenceManager) {
                        ((BundleDbPersistenceManager) pMgr).evictAllBundles();
                    }
                }
            });
        } catch (ItemStateException e) {
            throw new RepositoryException("Unable to empty the caches of the version storage", e);
        }
        reloadAfterChange();
    }

    /**
     * Checks, before any change, that the removal empties the tables of the version storage and no
     * other table.
     *
     * @return the persistence manager of the version storage
     * @throws RepositoryException if the configuration does not allow the removal
     */
    private BundleDbPersistenceManager checkRemovable() throws RepositoryException {
        if (repositoryContext == null) {
            throw new RepositoryException("The version manager has no repository to record the removal");
        }
        if (!(pMgr instanceof BundleDbPersistenceManager)) {
            throw new RepositoryException("Unsupported persistence manager for the version storage: "
                    + pMgr.getClass().getName());
        }
        if (!(ismLocking instanceof DefaultISMLocking)) {
            // only the default locking takes a write lock that excludes every reader
            throw new RepositoryException("Unsupported item state locking for the version storage: "
                    + ismLocking.getClass().getName());
        }
        BundleDbPersistenceManager bundlePm = (BundleDbPersistenceManager) pMgr;
        if (!bundlePm.useDbBlobStore()) {
            throw new RepositoryException("Unsupported storage of the binaries of the version storage: externalBLOBs is true");
        }
        String prefix = normalizePrefix(bundlePm.getSchemaObjectPrefix());
        if (prefix.isEmpty()) {
            throw new RepositoryException("The tables of the version storage need a schemaObjectPrefix");
        }
        for (WorkspaceConfig config : repositoryContext.getRepositoryConfig().getWorkspaceConfigs()) {
            Properties parameters = config.getPersistenceManagerConfig().getParameters();
            if (prefix.equals(normalizePrefix(parameters.getProperty("schemaObjectPrefix")))
                    && Objects.equals(bundlePm.getDataSourceName(), parameters.getProperty("dataSourceName"))) {
                throw new RepositoryException("The workspace " + config.getName()
                        + " uses the tables of the version storage");
            }
        }
        return bundlePm;
    }

    private static String normalizePrefix(String prefix) {
        return prefix == null ? "" : prefix.trim().toUpperCase(Locale.ENGLISH);
    }

    /**
     * Removes every version under the write lock of the versioning, which the caller holds.
     *
     * @param changed set to true when the TRUNCATE step starts, and back to false on a
     *        {@link BundleDbPersistenceManager.NothingRemovedException}. It stays false on a failure
     *        before that step.
     */
    private void removeAllContentLocked(final BundleDbPersistenceManager bundlePm, final AtomicBoolean changed)
            throws RepositoryException {
        boolean done = false;
        RepositoryException failure = null;
        try {
            versProvider.evictAll();
            sharedStateMgr.changeVersionStorage(new SharedItemStateManager.Change() {
                public void run() throws ItemStateException {
                    // the version storage also keeps jcr:system, the parent of its roots
                    final ChangeLog system = snapshotSystemNode();
                    Recovery recovery = new Recovery();
                    // any failure of the TRUNCATE step may follow a TRUNCATE, an Error included
                    changed.set(true);
                    try {
                        bundlePm.removeAllContent();
                    } catch (BundleDbPersistenceManager.NothingRemovedException e) {
                        changed.set(false);
                        recovery.fail(e);
                    } catch (ItemStateException e) {
                        recovery.fail(e);
                    } catch (RuntimeException e) {
                        recovery.fail(new ItemStateException("Unable to remove the versions", e));
                    }
                    // jcr:system and the roots come back after an exception of the removal, each
                    // step on its own. An Error skips them, and the startup creates them again
                    // when the TRUNCATE of BUNDLE removed them.
                    try {
                        if (!pMgr.exists(systemId)) {
                            pMgr.store(system);
                        }
                    } catch (ItemStateException e) {
                        recovery.fail(e);
                    }
                    try {
                        createRootsIfMissing();
                    } catch (ItemStateException e) {
                        recovery.fail(e);
                    }
                    recovery.throwIfFailed();
                }
            });
            done = true;
            log.info("Removed every version of the version storage");
        } catch (ItemStateException e) {
            failure = new RepositoryException("Unable to remove the versions", e);
            throw failure;
        } finally {
            try {
                reloadAfterChange();
            } catch (RepositoryException | RuntimeException e) {
                if (done) {
                    throw e;
                }
                // the removal failed first, and its exception names the cause
                if (failure != null) {
                    failure.addSuppressed(e);
                } else {
                    log.warn("Unable to reload the version storage after a failed removal", e);
                }
            }
        }
    }

    /**
     * Keeps the first failure of the steps of a removal, and adds the later ones to it.
     */
    private static final class Recovery {
        private ItemStateException first;

        void fail(ItemStateException e) {
            if (first == null) {
                first = e;
            } else {
                first.addSuppressed(e);
            }
        }

        void throwIfFailed() throws ItemStateException {
            if (first != null) {
                throw first;
            }
        }
    }

    /**
     * Copies jcr:system and its properties from the persistence manager into a change log that
     * stores them again as new items.
     */
    private ChangeLog snapshotSystemNode() throws ItemStateException {
        ChangeLog cl = new ChangeLog();
        NodeState current = pMgr.load(systemId);
        NodeState copy = pMgr.createNew(systemId);
        copy.copy(current, false);
        cl.added(copy);
        for (Name name : current.getPropertyNames()) {
            PropertyId id = new PropertyId(systemId, name);
            PropertyState prop = pMgr.createNew(id);
            prop.copy(pMgr.load(id), false);
            cl.added(prop);
        }
        return cl;
    }

    /**
     * {@inheritDoc}
     */
    public VirtualItemStateProvider getVirtualItemStateProvider() {
        return versProvider;
    }

    /**
     * Return the persistence manager.
     *
     * @return the persistence manager
     */
    public PersistenceManager getPersistenceManager() {
        return pMgr;
    }

    /**
     * {@inheritDoc}
     */
    public void close() throws Exception {
        // the state belongs to this repository, and the next one reads its own
        LegacyVersioning.reset(this);
        pMgr.close();
        fs.close();
    }

    /**
     * Returns the event state collection factory.
     * @return the event state collection factory.
     */
    public DynamicESCFactory getEscFactory() {
        return escFactory;
    }

    /**
     * {@inheritDoc}
     * <p>
     * This method must not be synchronized since it could cause deadlocks with
     * item-reading listeners in the observation thread.
     */
    @Override
    protected VersionHistoryInfo createVersionHistory(Session session,
                  final NodeState node, final NodeId copiedFrom)
            throws RepositoryException {
        NodeStateEx state = (NodeStateEx)
                escFactory.doSourced((SessionImpl) session, new SourcedTarget() {
            public Object run() throws RepositoryException {
                return internalCreateVersionHistory(node, copiedFrom);
            }
        });

        if (state == null) {
            throw new InvalidItemStateException(
                    "History already exists for node " + node.getNodeId());
        }
        Name root = NameConstants.JCR_ROOTVERSION;
        return new VersionHistoryInfo(
                state.getNodeId(),
                state.getState().getChildNodeEntry(root, 1).getId());
    }

    /**
     * {@inheritDoc}
     * <p>
     * This method must not be synchronized since it could cause deadlocks with
     * item-reading listeners in the observation thread.
     */
    public NodeId createActivity(Session session, final String title) throws RepositoryException {
        if (LegacyVersioning.skipsWrite("createActivity")) {
            return null;
        }
        NodeStateEx state = (NodeStateEx)
                escFactory.doSourced((SessionImpl) session, new SourcedTarget() {
            public Object run() throws RepositoryException {
                return internalCreateActivity(title);
            }
        });
        return state.getNodeId();
    }

    /**
     * {@inheritDoc}
     * <p>
     * This method must not be synchronized since it could cause deadlocks with
     * item-reading listeners in the observation thread.
     */
    public void removeActivity(Session session, final NodeId nodeId)
            throws RepositoryException {
        if (LegacyVersioning.skipsWrite("removeActivity")) {
            return;
        }
        escFactory.doSourced((SessionImpl) session, new SourcedTarget() {
            public Object run() throws RepositoryException {
                InternalActivityImpl act = (InternalActivityImpl) getItem(nodeId);
                internalRemoveActivity(act);
                return null;
            }
        });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean hasItem(NodeId id) {
        VersioningLock.ReadLock lock = acquireReadLock();
        try {
            return stateMgr.hasItemState(id);
        } finally {
            lock.release();
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected InternalVersionItem getItem(NodeId id)
            throws RepositoryException {

        if (id.equals(historiesId)) {
            return null;
        }
        if (id.equals(activitiesId)) {
            return null;
        }
        VersioningLock.ReadLock lock = acquireReadLock();
        try {
            synchronized (versionItems) {
                InternalVersionItem item = versionItems.get(id);
                if (item == null) {
                    item = createInternalVersionItem(id);
                    if (item != null) {
                        versionItems.put(id, item);
                    } else {
                        return null;
                    }
                }
                return item;
            }
        } finally {
            lock.release();
        }
    }
    /**
     * {@inheritDoc}
     *
     * this method currently does no modifications to the persistence and just
     * checks if the checkout is valid in respect to a possible activity set on
     * the session
     */
    public NodeId canCheckout(NodeStateEx state, NodeId activityId) throws RepositoryException {
        NodeId baseId = state.getPropertyValue(NameConstants.JCR_BASEVERSION).getNodeId();
        if (activityId != null) {
            // If there exists another workspace with node N' where N' also has version
            // history H, N' is checked out and the jcr:activity property of N'
            // references A, then the checkout fails with an
            // ActivityViolationException indicating which workspace currently has
            // the checkout.

            // we're currently leverage the fact, that only references to "real"
            // workspaces are recorded. so check all references if their sources
            // exist in 'this' workspace
            if (stateMgr.hasNodeReferences(activityId)) {
                try {
                    NodeReferences refs = stateMgr.getNodeReferences(activityId);
                    for (PropertyId id: refs.getReferences()) {
                        if (!state.hasNode(id.getParentId())) {
                            throw new ActivityViolationException("Unable to checkout. " +
                                    "Activity is already used for the same node in " +
                                    "another workspace.");
                        }
                    }
                } catch (ItemStateException e) {
                    throw new RepositoryException("Error during checkout.", e);
                }
            }

            // If there is a version in H that is not an eventual predecessor of N but
            // whose jcr:activity references A, then the checkout fails with an
            // ActivityViolationException
            InternalActivityImpl a = (InternalActivityImpl) getItem(activityId);
            NodeId historyId = state.getPropertyValue(NameConstants.JCR_VERSIONHISTORY).getNodeId();
            InternalVersionHistory history = (InternalVersionHistory) getItem(historyId);
            InternalVersion version = a.getLatestVersion(history);
            if (version != null) {
                InternalVersion baseVersion = (InternalVersion) getItem(baseId);
                while (baseVersion != null && !baseVersion.getId().equals(version.getId())) {
                    baseVersion = baseVersion.getLinearPredecessor();
                }
                if (baseVersion == null) {
                    throw new ActivityViolationException("Unable to checkout. " +
                            "Activity is used by another version on a different branch: " + version.getName());
                }
            }
        }
        return baseId;
    }

    /**
     * {@inheritDoc}
     * <p>
     * This method must not be synchronized since it could cause deadlocks with
     * item-reading listeners in the observation thread.
     */
    public InternalVersion checkin(
            Session session, final NodeStateEx node, final Calendar created)
            throws RepositoryException {
        return (InternalVersion) escFactory.doSourced(
                (SessionImpl) session,
                new SourcedTarget() {
                    public Object run() throws RepositoryException {
                        return checkin(node, created);
                    }
                });
    }

    /**
     * Performs clean up of the versions in the specified version histories. Clean up removes completely orphaned histories and in
     * non-orphaned histories removes unused versions.
     * 
     * @param session
     *            current JCR session
     * @param histories
     *            a list of version histories to process
     * @return a two element array with the first element as a count of completely deleted version histories and the second element as a
     *         count of deleted single version items
     * @throws VersionException
     *             in case of a version management operation error
     * @throws RepositoryException
     *             in case of a repository operation error
     * @since Jahia 6.6.1.6
     */
    public int[] purgeVersions(final Session session, final List<InternalVersionHistory> histories)
            throws VersionException, RepositoryException {
        final int[] counts = new int[] { 0, 0 };
        if (LegacyVersioning.skipsWrite("purgeVersions")) {
            return counts;
        }
        escFactory.doSourced((SessionImpl) session, new SourcedTarget() {
            public Object run() throws RepositoryException {
                int[] result = internalPurgeVersions(histories);
                counts[0] = result[0];
                counts[1] = result[1];
                return null;
            }
        });

        return counts;
    }
    
    /**
     * Performs removal of the specified versions which are unused (the check is done before the call to this method).
     * 
     * @param session
     *            current JCR session
     * @param unusedVersions
     *            a list of version items to process
     * @return the number of version items effectively removed
     * @throws RepositoryException
     *             in case of a repository operation error
     * @since Jahia 6.6.1.6
     */
    public int purgeUnusedVersions(SessionImpl session, final List<NodeId> unusedVersions) throws RepositoryException {
        if (LegacyVersioning.skipsWrite("purgeUnusedVersions")) {
            return 0;
        }
        final int count = (Integer) escFactory.doSourced((SessionImpl) session, new SourcedTarget() {
            public Object run() throws RepositoryException {
                return Integer.valueOf(internalPurgeUnusedVersions(unusedVersions));
            }
        });

        return count;
    }
    
    /**
     * {@inheritDoc}
     * <p>
     * This method must not be synchronized since it could cause deadlocks with
     * item-reading listeners in the observation thread.
     */
    public void removeVersion(Session session,
                              final InternalVersionHistory history,
                              final Name name)
            throws VersionException, RepositoryException {
        if (LegacyVersioning.skipsWrite("removeVersion")) {
            return;
        }

        if (!history.hasVersion(name)) {
            throw new VersionException("Version with name " + name.toString()
                    + " does not exist in this VersionHistory");
        }

        escFactory.doSourced((SessionImpl) session, new SourcedTarget() {
            public Object run() throws RepositoryException {
                internalRemoveVersion((InternalVersionHistoryImpl) history, name);
                return null;
            }
        });
    }

    /**
     * {@inheritDoc}
     * <p>
     * This method must not be synchronized since it could cause deadlocks with
     * item-reading listeners in the observation thread.
     */
    public void removeVersionHistory(Session session, final InternalVersionHistory history) throws RepositoryException {
        if (LegacyVersioning.skipsWrite("removeVersionHistory")) {
            return;
        }
        escFactory.doSourced((SessionImpl) session, new SourcedTarget() {
            public Object run() throws RepositoryException {
                internalRemoveVersionHistory((InternalVersionHistoryImpl) history);
                return null;
            }
        });
    }

    /**
     * {@inheritDoc}
     * <p>
     * This method must not be synchronized since it could cause deadlocks with
     * item-reading listeners in the observation thread.
     */
    public InternalVersion setVersionLabel(Session session,
                                           final InternalVersionHistory history,
                                           final Name version, final Name label,
                                           final boolean move)
            throws RepositoryException {
        if (LegacyVersioning.skipsWrite("setVersionLabel")) {
            return null;
        }

        return (InternalVersion)
                escFactory.doSourced((SessionImpl) session, new SourcedTarget() {
            public Object run() throws RepositoryException {
                return setVersionLabel((InternalVersionHistoryImpl) history, version, label, move);
            }
        });
    }

    /**
     * Invoked by some external source to indicate that some items in the
     * versions tree were updated. Version histories are reloaded if possible.
     * Matching items are removed from the cache.
     *
     * @param items items updated
     */
    public void itemsUpdated(Collection<InternalVersionItem> items) {
        VersioningLock.ReadLock lock = acquireReadLock();
        try {
            synchronized (versionItems) {
                for (InternalVersionItem item : items) {
                    InternalVersionItem cached = versionItems.remove(item.getId());
                    if (cached != null) {
                        if (cached instanceof InternalVersionHistoryImpl) {
                            InternalVersionHistoryImpl vh = (InternalVersionHistoryImpl) cached;
                            try {
                                vh.reload();
                                versionItems.put(vh.getId(), vh);
                            } catch (RepositoryException e) {
                                log.warn("Unable to update version history: " + e.toString());
                            }
                        }
                    }
                }
            }
        } finally {
            lock.release();
        }
    }

    /**
     * Set an event channel to inform about updates.
     *
     * @param eventChannel event channel
     */
    public void setEventChannel(UpdateEventChannel eventChannel) {
        sharedStateMgr.setEventChannel(eventChannel);
        eventChannel.setListener(this);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected void itemDiscarded(InternalVersionItem item) {
        // evict removed item from cache
        VersioningLock.ReadLock lock = acquireReadLock();
        try {
            versionItems.remove(item.getId());
        } finally {
            lock.release();
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected boolean hasItemReferences(NodeId id)
            throws RepositoryException {
        return stateMgr.hasNodeReferences(id);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected NodeStateEx getNodeStateEx(NodeId parentNodeId)
            throws RepositoryException {
        try {
            NodeState state = (NodeState) stateMgr.getItemState(parentNodeId);
            return new NodeStateEx(stateMgr, ntReg, state, null);
        } catch (ItemStateException e) {
            throw new RepositoryException(e);
        }
    }

    /**
     * returns the version history root node
     *
     * @return the version history root node
     */
    @Override
    protected NodeStateEx getHistoryRoot() {
        return historyRoot;
    }

    /**
     * returns the activities root node
     *
     * @return the activities root node
     */
    @Override
    protected NodeStateEx getActivitiesRoot() {
        return activitiesRoot;
    }

    /**
     * Returns the shared item state manager.
     * @return the shared item state manager.
     */
    protected SharedItemStateManager getSharedStateMgr() {
        return sharedStateMgr;
    }

    /**
     * Creates a <code>VersionItemStateManager</code> or derivative.
     *
     * @param pMgr          persistence manager
     * @param rootId        root node id
     * @param ntReg         node type registry
     * @param cacheFactory  cache factory
     * @param ismLocking    the ISM locking implementation
     * @return item state manager
     * @throws ItemStateException if an error occurs
     */
    protected VersionItemStateManager createItemStateManager(PersistenceManager pMgr,
                                                             NodeId rootId,
                                                             NodeTypeRegistry ntReg,
                                                             ItemStateCacheFactory cacheFactory,
                                                             ISMLocking ismLocking,
                                                             NodeIdFactory nodeIdFactory)
            throws ItemStateException {
        return new VersionItemStateManager(pMgr, rootId, ntReg, cacheFactory, ismLocking, nodeIdFactory);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Not used.
     */
    public void stateCreated(ItemState created) {
    }

    /**
     * {@inheritDoc}
     * <p>
     * Not used.
     */
    public void stateModified(ItemState modified) {
    }

    /**
     * {@inheritDoc}
     * <p>
     * Remove item from cache on removal.
     */
    public void stateDestroyed(ItemState destroyed) {
        // evict removed item from cache
        VersioningLock.ReadLock lock = acquireReadLock();
        try {
            versionItems.remove(destroyed.getId());
        } finally {
            lock.release();
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Not used.
     */
    public void stateDiscarded(ItemState discarded) {
    }

    //--------------------------------------------------< UpdateEventListener >

    /**
     * {@inheritDoc}
     */
    public void externalUpdate(ChangeLog changes, List<EventState> events,
                               long timestamp, String userData)
            throws RepositoryException {
        EventStateCollection esc = getEscFactory().createEventStateCollection(null);
        esc.addAll(events);
        esc.setTimestamp(timestamp);
        esc.setUserData(userData);

        sharedStateMgr.externalUpdate(changes, esc);

        Collection<InternalVersionItem> items =
            new ArrayList<InternalVersionItem>();
        synchronized (versionItems) {
            for (Map.Entry<ItemId, InternalVersionItem> entry : versionItems
                    .entrySet()) {
                if (changes.has(entry.getKey())) {
                    items.add(entry.getValue());
                }
            }
        }
        itemsUpdated(items);
    }

    //--------------------------------------------------------< inner classes >

    public static final class DynamicESCFactory implements EventStateCollectionFactory {

        /**
         * the observation manager
         */
        private final DelegatingObservationDispatcher obsMgr;

        /**
         * The event source of the current thread.
         */
        private final ThreadLocal<SessionImpl> source =
            new ThreadLocal<SessionImpl>();

        /**
         * Creates a new event state collection factory
         * @param obsMgr dispatcher
         */
        public DynamicESCFactory(DelegatingObservationDispatcher obsMgr) {
            this.obsMgr = obsMgr;
        }

        /**
         * {@inheritDoc}
         * <p>
         * This object uses one instance of a <code>LocalItemStateManager</code>
         * to update data on behalf of many sessions. In order to maintain the
         * association between update operation and session who actually invoked
         * the update, an internal event source is used.
         */
        public EventStateCollection createEventStateCollection()
                throws RepositoryException {
            SessionImpl session = source.get();
            if (session != null) {
                return createEventStateCollection(session);
            } else {
                throw new RepositoryException("Unknown event source.");
            }
        }

        /**
         * {@inheritDoc}
         * <p>
         * This object uses one instance of a <code>LocalItemStateManager</code>
         * to update data on behalf of many sessions. In order to maintain the
         * association between update operation and session who actually invoked
         * the update, an internal event source is used.
         */
        public EventStateCollection createEventStateCollection(SessionImpl source) {
            return obsMgr.createEventStateCollection(source, SYSTEM_PATH);
        }

        /**
         * Executes the given runnable using the given event source.
         *
         * @param eventSource event source
         * @param runnable the runnable to execute
         * @return the return value of the executed runnable
         * @throws RepositoryException if an error occurs
         */
        public Object doSourced(SessionImpl eventSource, SourcedTarget runnable)
                throws RepositoryException {
            source.set(eventSource);
            try {
                return runnable.run();
            } finally {
                source.remove();
            }
        }

    }

    private abstract class SourcedTarget {
        public abstract Object run() throws RepositoryException;
    }

}
