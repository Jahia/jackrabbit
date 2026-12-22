package org.apache.jackrabbit.core;

import junit.framework.Test;
import junit.framework.TestSuite;

import org.apache.jackrabbit.core.version.VersionStorageRemovalFollowTest;

/**
 * Runs {@link LegacyVersioningTest} and {@link VersionStorageRemovalFollowTest} in a sequential suite
 * of their own. The state of the JCR
 * versioning is global to the JVM, and the concurrent suite of {@link TestAll} would run the other
 * versioning tests while the writes are off.
 */
public class LegacyVersioningTestAll {

    public static Test suite() {
        TestSuite suite = new TestSuite("Legacy versioning tests");
        suite.addTestSuite(LegacyVersioningTest.class);
        suite.addTestSuite(VersionStorageRemovalFollowTest.class);
        return suite;
    }
}
