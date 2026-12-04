package org.apache.jackrabbit.core.version;

import junit.framework.TestCase;

/**
 * Tests the class that the debug message of a skipped write names as its caller.
 */
public class LegacyVersioningCallerTest extends TestCase {

    public void testCallerSkipsJackrabbitAndTheJahiaWrappers() {
        StackTraceElement[] stack = {
                frame("org.apache.jackrabbit.core.version.LegacyVersioning"),
                frame("org.apache.jackrabbit.core.VersionManagerImpl"),
                frame("org.jahia.services.content.JCRWorkspaceWrapper$VersionManagerWrapper$1"),
                frame("org.jahia.services.content.JCRObservationManager"),
                frame("org.jahia.services.content.JCRWorkspaceWrapper$VersionManagerWrapper"),
                frame("org.jahia.services.content.JCRTemplate"),
                frame("org.jahia.services.content.decorator.JCRFileNode"),
                frame("java.lang.reflect.Method"),
                frame("org.example.module.Publisher"),
                frame("org.jahia.services.content.JCRPublicationService")};
        assertEquals("org.example.module.Publisher", LegacyVersioning.findCaller(stack));
    }

    public void testCallerOfAStackWithNoOtherClassIsUnknown() {
        StackTraceElement[] stack = {frame("org.apache.jackrabbit.core.VersionManagerImpl")};
        assertEquals("unknown", LegacyVersioning.findCaller(stack));
    }

    private static StackTraceElement frame(String className) {
        return new StackTraceElement(className, "call", null, -1);
    }
}
