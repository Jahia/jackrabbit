package org.apache.jackrabbit.core.version;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import javax.jcr.UnsupportedRepositoryOperationException;

import org.apache.jackrabbit.spi.Name;
import org.apache.jackrabbit.spi.QPropertyDefinition;
import org.apache.jackrabbit.spi.commons.name.NameConstants;
import org.apache.jackrabbit.spi.commons.name.NameFactoryImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Jahia switch that turns off the JCR versioning of the repository.
 * <p>
 * Once disabled, the repository creates no version history and treats every node as checked out.
 * A save removes the versioning properties of each versionable node it writes. A new node, a new
 * mixin and a workspace import get no <code>jcr:isCheckedOut</code>, although the node type
 * creates it automatically.
 * <p>
 * The version API behaves as follows:
 * <ul>
 * <li><code>checkout</code> resolves its path and does nothing else, and <code>isCheckedOut</code>
 * returns true.</li>
 * <li><code>setActivity</code> and <code>getActivity</code> keep working, because they only
 * change the session.</li>
 * <li>Every other call of <code>VersionManager</code> throws an
 * {@link UnsupportedRepositoryOperationException}, <code>update</code> included, on any node.</li>
 * <li>The label and removal calls of <code>VersionHistory</code> throw the same exception.</li>
 * </ul>
 * <p>
 * The switch goes one way while the repository runs. The repository records the switch in its
 * version storage, reads that record at startup, and resets the switch when the repository
 * closes. The switch is a
 * static field, because a JVM runs one Jahia repository. Only a repository that turned the switch
 * off resets it.
 */
public final class LegacyVersioning {

    private static final Logger log = LoggerFactory.getLogger(LegacyVersioning.class);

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

    /**
     * The property on the root of the version storage that records the switch. The repository
     * reads it at startup, so the switch survives a restart.
     */
    public static final Name MARKER = NameFactoryImpl.getInstance().create(Name.NS_REP_URI, "legacyVersioningDisabled");

    private static volatile boolean disabled;

    private LegacyVersioning() {
    }

    /**
     * Turns the versioning off for the life of the repository. Only the version manager calls it,
     * after it records the switch in the version storage.
     */
    static synchronized void disable() {
        if (!disabled) {
            disabled = true;
            log.info("JCR versioning is disabled");
        }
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
     * Returns true when a node must not get the given automatically created property: the
     * versioning is disabled, and the property is a versioning property.
     *
     * @param def the definition of the property
     * @return true to skip the property
     */
    public static boolean skipsAutoCreated(QPropertyDefinition def) {
        return disabled && isVersioningProperty(def);
    }

    /**
     * Turns the versioning on again, when the repository closes. The next repository reads the
     * record of its own version storage at startup.
     */
    static synchronized void reset() {
        disabled = false;
    }

    public static boolean isDisabled() {
        return disabled;
    }

    /**
     * Throws when the versioning is disabled.
     *
     * @param operation the name of the refused operation, for the message
     * @throws UnsupportedRepositoryOperationException when the versioning is disabled
     */
    public static void check(String operation) throws UnsupportedRepositoryOperationException {
        if (disabled) {
            throw new UnsupportedRepositoryOperationException(
                    "JCR versioning is disabled: " + operation + " is not supported");
        }
    }
}
