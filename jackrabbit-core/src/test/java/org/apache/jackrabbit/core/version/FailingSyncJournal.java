package org.apache.jackrabbit.core.version;

import java.util.concurrent.atomic.AtomicInteger;

import org.apache.jackrabbit.core.journal.DatabaseJournal;
import org.apache.jackrabbit.core.journal.JournalException;

/**
 * A database journal whose periodic syncs fail on the request of a test.
 */
public class FailingSyncJournal extends DatabaseJournal {

    private static final AtomicInteger failures = new AtomicInteger();

    private static volatile boolean failing;

    /**
     * Makes every later periodic sync fail, or stops these failures and resets their count.
     *
     * @param fail true to make the syncs fail
     */
    public static void failSyncs(boolean fail) {
        failing = fail;
        if (!fail) {
            failures.set(0);
        }
    }

    /**
     * Returns the number of the syncs that failed on the request of the test.
     *
     * @return the number of the failed syncs
     */
    public static int getFailures() {
        return failures.get();
    }

    @Override
    public void sync(boolean startup) throws JournalException {
        if (failing && !startup) {
            failures.incrementAndGet();
            throw new JournalException("The test refuses the sync");
        }
        super.sync(startup);
    }
}
