package org.apache.jackrabbit.core.version;

import java.util.concurrent.atomic.AtomicReference;

import org.apache.jackrabbit.core.id.NodeId;
import org.apache.jackrabbit.core.persistence.pool.H2PersistenceManager;
import org.apache.jackrabbit.core.state.ItemStateException;

/**
 * A persistence manager of the version storage that a test controls: its next eviction of the
 * bundle cache can fail, and an action of the test can run before its next check of a node.
 */
public class ControlledPersistenceManager extends H2PersistenceManager {

    private static final AtomicReference<Runnable> BEFORE_NEXT_EXISTS = new AtomicReference<Runnable>();

    private static volatile boolean failNext;

    /**
     * Makes the next eviction of the bundle cache fail, or cancels that request.
     *
     * @param fail true to make the next eviction fail
     */
    public static void failNextEviction(boolean fail) {
        failNext = fail;
    }

    /**
     * Returns true until an eviction fails on the request of the test.
     *
     * @return true when the next eviction fails
     */
    public static boolean isFailurePending() {
        return failNext;
    }

    /**
     * Runs the action once, before the next check of a node. The first check of a version manager
     * comes from its constructor.
     *
     * @param action the action, or null to cancel it
     */
    public static void beforeNextExists(Runnable action) {
        BEFORE_NEXT_EXISTS.set(action);
    }

    @Override
    public boolean exists(NodeId id) throws ItemStateException {
        Runnable action = BEFORE_NEXT_EXISTS.getAndSet(null);
        if (action != null) {
            action.run();
        }
        return super.exists(id);
    }

    @Override
    public synchronized void evictAllBundles() {
        if (failNext) {
            failNext = false;
            throw new IllegalStateException("The test refuses the eviction of the bundles");
        }
        super.evictAllBundles();
    }
}
