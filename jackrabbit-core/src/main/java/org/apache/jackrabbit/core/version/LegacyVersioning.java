package org.apache.jackrabbit.core.version;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import javax.jcr.UnsupportedRepositoryOperationException;

import org.apache.jackrabbit.spi.Name;
import org.apache.jackrabbit.spi.commons.name.NameConstants;
import org.apache.jackrabbit.spi.commons.name.NameFactoryImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Jahia switch that turns off the JCR versioning of the repository.
 * <p>
 * Once disabled, the repository creates no version history and treats every node as checked out.
 * <code>checkout</code> does nothing. The other calls of the version API that write or read the
 * version storage throw an {@link UnsupportedRepositoryOperationException}: the calls of
 * <code>VersionManager</code>, the label and removal calls of <code>VersionHistory</code>, and
 * the activity and configuration calls. A save removes the versioning properties of each
 * versionable node it writes.
 * <p>
 * The switch goes one way while the repository runs. The repository records it in its version
 * storage, reads that record at startup, and resets the switch when it closes. A JVM runs one
 * Jahia repository, so the switch is a static field.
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
     * The property on the root of the version storage that records the switch. The repository
     * reads it at startup, so the switch survives a restart.
     */
    public static final Name MARKER = NameFactoryImpl.getInstance().create(Name.NS_REP_URI, "legacyVersioningDisabled");

    private static volatile boolean disabled;

    private LegacyVersioning() {
    }

    /**
     * Turns the versioning off for the life of the JVM.
     */
    public static synchronized void disable() {
        if (!disabled) {
            disabled = true;
            log.info("JCR versioning is disabled");
        }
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
