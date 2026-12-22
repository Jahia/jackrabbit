package org.apache.jackrabbit.core.version;

import org.apache.jackrabbit.core.persistence.pool.H2PersistenceManager;

/**
 * A persistence manager of the version storage whose next eviction of the bundle cache fails on
 * the request of a test.
 */
public class FailingEvictionPersistenceManager extends H2PersistenceManager {

    private static volatile boolean failNext;

    /**
     * Makes the next eviction of the bundle cache fail, or cancels that request.
     *
     * @param fail true to make the next eviction fail
     */
    public static void failNextEviction(boolean fail) {
        failNext = fail;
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
