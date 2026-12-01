package org.apache.jackrabbit.core.version;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.jackrabbit.spi.Name;
import org.apache.jackrabbit.spi.QPropertyDefinition;
import org.apache.jackrabbit.spi.commons.name.NameConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Jahia state of the JCR versioning of the repository.
 * <p>
 * The system property {@link #WRITES_PROPERTY} turns off every write of the JCR versioning. It is
 * on by default, as upstream. The repository reads it when it starts. With the writes off:
 * <ul>
 * <li>The repository creates no version history, and treats every node as checked out. A new
 * node, a new mixin and a workspace import get no <code>jcr:isCheckedOut</code>, although the node
 * type creates it automatically.</li>
 * <li>Each write of the version API does nothing and logs a warning that names the class of its
 * caller: checkin, checkout, checkpoint, restore, merge, the labels, the removal of a
 * version, the configurations and the activities.</li>
 * <li>Until the removal of the version storage, the reads of the version API keep working, so the
 * versions written before stay readable.</li>
 * </ul>
 * <p>
 * Once the removal of the version storage starts, the repository records it in its file system.
 * Once the removal empties a table, and at each startup with that record, the version storage counts
 * as removed. A read of a version history or of a base version then throws
 * {@link javax.jcr.UnsupportedRepositoryOperationException}, and a save removes the versioning
 * properties of each versionable node it writes, because their targets no longer exist.
 * <p>
 * The state is a set of static fields, because a JVM runs one Jahia repository. The version manager
 * of that repository sets them when it starts, and resets them when it closes.
 */
public final class LegacyVersioning {

    private static final Logger log = LoggerFactory.getLogger(LegacyVersioning.class);

    /**
     * The system property that turns the writes of the JCR versioning off, with the value
     * <code>false</code>. Any other value, or no value, keeps them on.
     */
    public static final String WRITES_PROPERTY = "org.apache.jackrabbit.version.writes";

    /**
     * The properties that the versioning writes on a versionable node.
     */
    public static final Set<Name> NODE_PROPERTIES = Collections.unmodifiableSet(new HashSet<Name>(Arrays.asList(
            NameConstants.JCR_VERSIONHISTORY,
            NameConstants.JCR_BASEVERSION,
            NameConstants.JCR_PREDECESSORS,
            NameConstants.JCR_ISCHECKEDOUT,
            NameConstants.JCR_MERGEFAILED,
            NameConstants.JCR_ACTIVITY,
            NameConstants.JCR_CONFIGURATION)));

    /**
     * The versioning properties of a node whose target lies in the version storage. The target of
     * <code>jcr:configuration</code> lies in the workspace, so the list leaves it out.
     */
    public static final Set<Name> VERSION_STORAGE_REFERENCES = Collections.unmodifiableSet(new HashSet<Name>(Arrays.asList(
            NameConstants.JCR_VERSIONHISTORY,
            NameConstants.JCR_BASEVERSION,
            NameConstants.JCR_PREDECESSORS,
            NameConstants.JCR_MERGEFAILED,
            NameConstants.JCR_ACTIVITY)));

    private static volatile boolean disabled;

    private static volatile boolean removed;

    /**
     * The version manager that configured the state, and that alone resets it.
     */
    private static Object owner;

    /**
     * The pairs of an operation and a caller class that logged a warning already. Later calls log
     * at debug level, so a caller in a loop does not flood the log.
     */
    private static final Set<String> warned = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private LegacyVersioning() {
    }

    /**
     * Reads {@link #WRITES_PROPERTY}, and takes the state of the version storage that the
     * repository recorded. Only the version manager calls it, when the repository starts.
     *
     * @param manager the version manager of the repository
     * @param storageRemoved true when the repository recorded the removal of the version storage
     */
    static synchronized void configure(Object manager, boolean storageRemoved) {
        owner = manager;
        disabled = "false".equalsIgnoreCase(System.getProperty(WRITES_PROPERTY));
        removed = storageRemoved;
        if (disabled) {
            log.info("The writes of the JCR versioning are disabled");
        }
        if (removed) {
            log.info("The version storage is removed");
            if (!disabled) {
                log.warn("The version storage is removed, but the writes of the JCR versioning are on: set "
                        + WRITES_PROPERTY + " to false");
            }
        }
    }

    /**
     * Records that the removal of the version storage started. Only the version manager calls it,
     * after it recorded the removal in the file system of the repository.
     */
    static synchronized void markRemoved() {
        removed = true;
    }

    /**
     * Returns to the state of upstream Jackrabbit, when the repository that configured the state
     * closes. A second repository of the JVM that closes changes nothing.
     *
     * @param manager the version manager of the repository that closes
     */
    static synchronized void reset(Object manager) {
        if (manager != owner) {
            return;
        }
        owner = null;
        disabled = false;
        removed = false;
        warned.clear();
    }

    /**
     * Returns true when the writes of the JCR versioning are off.
     *
     * @return true when {@link #WRITES_PROPERTY} is false
     */
    public static boolean isDisabled() {
        return disabled;
    }

    /**
     * Returns true once the removal of the version storage started, in this JVM or before a
     * restart. The version storage then keeps no version, or fewer and fewer of them.
     *
     * @return true when the repository recorded the removal
     */
    public static boolean isRemoved() {
        return removed;
    }

    /**
     * Returns true when the given definition is a versioning property of a node: a property that
     * <code>mix:versionable</code> or <code>mix:simpleVersionable</code> declares.
     *
     * @param def the definition of the property
     * @return true for a versioning property
     */
    public static boolean isVersioningProperty(QPropertyDefinition def) {
        Name declaringType = def.getDeclaringNodeType();
        return NODE_PROPERTIES.contains(def.getName())
                && (NameConstants.MIX_VERSIONABLE.equals(declaringType)
                || NameConstants.MIX_SIMPLE_VERSIONABLE.equals(declaringType));
    }

    /**
     * Returns true when a node must not get the given automatically created property: the writes
     * are off, and the property is a versioning property.
     *
     * @param def the definition of the property
     * @return true to skip the property
     */
    public static boolean skipsAutoCreated(QPropertyDefinition def) {
        return disabled && isVersioningProperty(def);
    }

    /**
     * Returns true when the writes are off, so that the caller skips the given write of the version
     * API. It then logs a warning that names the class of the caller. A warning appears once for
     * each pair of an operation and a caller class, and the later calls log at debug level.
     *
     * @param operation the name of the skipped operation, for the message
     * @return true when the caller must skip the write
     */
    public static boolean skipsWrite(String operation) {
        if (!disabled) {
            return false;
        }
        String caller = findCaller();
        if (warned.add(operation + '@' + caller)) {
            log.warn("The writes of the JCR versioning are disabled: {} does nothing. Caller: {}", operation, caller);
        } else if (log.isDebugEnabled()) {
            log.debug("The writes of the JCR versioning are disabled: {} does nothing. Caller: {}", operation, caller);
        }
        return true;
    }

    /**
     * Returns the first class of the stack outside Jackrabbit, the JDK and the JCR wrappers of
     * Jahia, which only pass the call on.
     */
    private static String findCaller() {
        return findCaller(new Throwable().getStackTrace());
    }

    static String findCaller(StackTraceElement[] stack) {
        for (StackTraceElement frame : stack) {
            String name = frame.getClassName();
            if (!isPassThrough(name)) {
                return name;
            }
        }
        return "unknown";
    }

    private static boolean isPassThrough(String className) {
        if (className.startsWith("org.apache.jackrabbit.") || className.startsWith("java.")
                || className.startsWith("javax.") || className.startsWith("jdk.")
                || className.startsWith("sun.") || className.startsWith("com.sun.")) {
            return true;
        }
        // the JCR wrappers of Jahia, such as JCRNodeWrapperImpl and JCRWorkspaceWrapper$VersionManagerWrapper,
        // the decorators of the nodes, and the classes that run their callbacks
        return className.startsWith("org.jahia.services.content.decorator.")
                || className.startsWith("org.jahia.services.content.JCR") && className.contains("Wrapper")
                || className.startsWith("org.jahia.services.content.JCRObservationManager")
                || className.startsWith("org.jahia.services.content.JCRTemplate");
    }
}
