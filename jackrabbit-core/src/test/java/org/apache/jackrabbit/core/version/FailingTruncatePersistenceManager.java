package org.apache.jackrabbit.core.version;

import java.sql.SQLException;

import org.apache.jackrabbit.core.id.NodeId;
import org.apache.jackrabbit.core.persistence.pool.DerbyPersistenceManager;
import org.apache.jackrabbit.core.state.ItemStateException;
import org.apache.jackrabbit.core.state.NoSuchItemStateException;
import org.apache.jackrabbit.core.state.NodeState;

/**
 * A persistence manager of the version storage whose removal fails at the step that a test chooses.
 * By default, its first TRUNCATE fails, as with a database account that lacks the privilege.
 */
public class FailingTruncatePersistenceManager extends DerbyPersistenceManager {

    /**
     * The step of the removal that fails.
     */
    public enum Failure {
        /** The first TRUNCATE fails, so no row is gone. */
        FIRST_TRUNCATE,
        /** The first TRUNCATE empties its table, and the second one fails. */
        SECOND_TRUNCATE,
        /** A read of jcr:system fails before the TRUNCATE. */
        LOAD_BEFORE_TRUNCATE,
        /** A read of jcr:system throws a runtime exception before the TRUNCATE. */
        RUNTIME_BEFORE_TRUNCATE,
        /** The first TRUNCATE empties its table, and an {@link Error} follows it. */
        ERROR_AFTER_FIRST_TRUNCATE
    }

    private static volatile Failure failure = Failure.FIRST_TRUNCATE;

    /**
     * Chooses the step that fails.
     *
     * @param step the step that fails
     */
    public static void fail(Failure step) {
        failure = step;
    }

    @Override
    public synchronized NodeState load(NodeId id) throws NoSuchItemStateException, ItemStateException {
        if (failure == Failure.LOAD_BEFORE_TRUNCATE) {
            throw new ItemStateException("The test refuses the read of " + id);
        }
        if (failure == Failure.RUNTIME_BEFORE_TRUNCATE) {
            throw new IllegalStateException("The test breaks the read of " + id);
        }
        return super.load(id);
    }

    @Override
    public synchronized void removeAllContent() throws ItemStateException {
        if (failure != Failure.SECOND_TRUNCATE && failure != Failure.ERROR_AFTER_FIRST_TRUNCATE) {
            throw new NothingRemovedException("The test refuses the TRUNCATE", null);
        }
        try {
            conHelper.exec("truncate table " + schemaObjectPrefix + "BUNDLE");
        } catch (SQLException e) {
            throw new ItemStateException("Unable to truncate the bundles", e);
        } finally {
            evictAllBundles();
        }
        if (failure == Failure.ERROR_AFTER_FIRST_TRUNCATE) {
            throw new LinkageError("The test breaks the driver after the TRUNCATE of the bundles");
        }
        throw new ItemStateException("The test refuses the TRUNCATE of the references");
    }
}
