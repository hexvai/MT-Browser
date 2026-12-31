package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StealthModeTest {

    @Test
    public void stealthOnDisablesEveryCaptureSurface() {
        assertFalse(StealthMode.shouldInjectHooks(true));
        assertFalse(StealthMode.shouldExposeBridge(true));
        assertFalse(StealthMode.shouldRecordRequests(true));
        assertFalse(StealthMode.shouldShowFloatingButton(true));
        assertFalse(StealthMode.devToolsAllowed(true));
    }

    @Test
    public void stealthOffRestoresNormalFunctionality() {
        assertTrue(StealthMode.shouldInjectHooks(false));
        assertTrue(StealthMode.shouldExposeBridge(false));
        assertTrue(StealthMode.shouldRecordRequests(false));
        assertTrue(StealthMode.shouldShowFloatingButton(false));
        assertTrue(StealthMode.devToolsAllowed(false));
    }

    @Test
    public void killSwitchCallsHookTeardownAndIsSafeWhenAbsent() {
        String script = StealthMode.killSwitchScript();
        assertTrue(script.contains("window.__mtmKill"));
        // Guarded: pages that never received the hook must not throw.
        assertTrue(script.contains("if(window.__mtmKill)"));
        assertTrue(script.contains("catch(e)"));
    }

    @Test
    public void injectablePagesAreWebPagesOnly() {
        assertTrue(StealthMode.isInjectablePage("https://example.com/watch"));
        assertTrue(StealthMode.isInjectablePage("http://192.168.1.1/"));
        assertFalse(StealthMode.isInjectablePage("about:blank"));
        assertFalse(StealthMode.isInjectablePage("data:text/html,hi"));
        assertFalse(StealthMode.isInjectablePage(""));
        assertFalse(StealthMode.isInjectablePage(null));
    }

    @Test
    public void defaultStateIsOffBeforeInit() {
        // No init() in unit tests: capture must behave as before stealth
        // existed until the persisted flag is loaded at app start.
        assertEquals(false, StealthMode.isEnabled());
    }
}
