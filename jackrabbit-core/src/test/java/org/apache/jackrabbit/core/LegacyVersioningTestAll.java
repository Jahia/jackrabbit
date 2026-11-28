package org.apache.jackrabbit.core;

import junit.framework.Test;
import junit.framework.TestSuite;

/**
 * Runs {@link LegacyVersioningTest} in a sequential suite of its own. The switch of the JCR
 * versioning is global to the JVM, and the concurrent suite of {@link TestAll} would run the other
 * versioning tests while the switch is off.
 */
public class LegacyVersioningTestAll {

    public static Test suite() {
        TestSuite suite = new TestSuite("Legacy versioning tests");
        suite.addTestSuite(LegacyVersioningTest.class);
        return suite;
    }
}
