package org.apache.jackrabbit.core.version;

import org.apache.jackrabbit.core.persistence.pool.DerbyPersistenceManager;
import org.apache.jackrabbit.core.state.ItemStateException;

/**
 * A persistence manager of the version storage whose first TRUNCATE fails, as with a database
 * account that lacks the privilege.
 */
public class FailingTruncatePersistenceManager extends DerbyPersistenceManager {

    @Override
    public synchronized void removeAllContent() throws ItemStateException {
        throw new NothingRemovedException("The test refuses the TRUNCATE", null);
    }
}
