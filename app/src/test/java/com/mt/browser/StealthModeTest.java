package com.mt.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StealthModeTest {

    @Test
    public void stealthOnDisablesOnlyMediaCapture() {
        assertFalse(StealthMode.shouldInjectMediaHooks(true));
        assertFalse(StealthMode.shouldRecordMediaRequests(true));
        assertFalse(StealthMode.shouldShowFloatingButton(true));
        assertFalse(StealthMode.mediaCaptureAllowed(true));
    }

    @Test
    public void stealthOnKeepsDevToolsOn() {
        assertTrue(StealthMode.shouldInjectInspectorHooks(true));
        assertTrue(StealthMode.shouldExposeBridge(true));
        assertTrue(StealthMode.shouldRecordInspectorRequests(true));
        assertTrue(StealthMode.devToolsAllowed(true));
    }

    @Test
    public void stealthOffRestoresNormalFunctionality() {
        assertTrue(StealthMode.shouldInjectMediaHooks(false));
        assertTrue(StealthMode.shouldInjectInspectorHooks(false));
        assertTrue(StealthMode.shouldExposeBridge(false));
        assertTrue(StealthMode.shouldRecordMediaRequests(false));
        assertTrue(StealthMode.shouldRecordInspectorRequests(false));
        assertTrue(StealthMode.shouldShowFloatingButton(false));
        assertTrue(StealthMode.devToolsAllowed(false));
        assertTrue(StealthMode.mediaCaptureAllowed(false));
    }

    @Test
    public void hookScriptVariantsGateMediaOnly() {
        String full = MediaBridge.script(true);
        String inspectorOnly = MediaBridge.script(false);
        assertTrue(full.contains("var MEDIA=1;"));
        assertTrue(inspectorOnly.contains("var MEDIA=0;"));
        // Both variants carry the inspector capture and the toggle hooks.
        for (String script : new String[]{full, inspectorOnly}) {
            assertTrue(script.contains("reportNet"));
            assertTrue(script.contains("reportPlainEx"));
            assertTrue(script.contains("window.__mtmKillMedia=killMedia;"));
            assertTrue(script.contains("window.__mtmMediaOn=function()"));
            assertTrue(script.contains("if(MEDIA){installMedia();}"));
        }
    }

    @Test
    public void mediaToggleScriptsAreGuardedWhenHookAbsent() {
        String kill = StealthMode.mediaKillSwitchScript();
        assertTrue(kill.contains("if(window.__mtmKillMedia)"));
        assertTrue(kill.contains("catch(e)"));
        String on = StealthMode.mediaOnScript();
        assertTrue(on.contains("if(window.__mtmMediaOn)"));
        assertTrue(on.contains("catch(e)"));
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
