package org.neocedrus.findit;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class GuidanceTest {
    @Test
    public void commandsKeepDescriptionsAndRouteSearchControls() {
        assertEquals(new Guidance.Command(Guidance.Action.FIND, "black wallet"),
                Guidance.command("Can you find my black wallet, please?"));
        assertEquals(new Guidance.Command(Guidance.Action.FIND, "reading glasses"),
                Guidance.command("Change target to my reading glasses."));
        assertEquals(new Guidance.Command(Guidance.Action.FIND, "red mug"),
                Guidance.command("Where's my red mug?"));
        assertEquals(new Guidance.Command(Guidance.Action.FIND, "keys"),
                Guidance.command("Find me my keys"));
        assertEquals(new Guidance.Command(Guidance.Action.STOP, ""),
                Guidance.command("I found it, stop searching."));
        assertEquals(new Guidance.Command(Guidance.Action.STOP, ""),
                Guidance.command("I found it. Stop searching."));
        assertEquals(new Guidance.Command(Guidance.Action.STOP, ""),
                Guidance.command("Cancel"));
        assertEquals(new Guidance.Command(Guidance.Action.START, ""), Guidance.command("Resume"));
        assertEquals(new Guidance.Command(Guidance.Action.LAST_SEEN, "keys"),
                Guidance.command("Where did you last see my keys?"));
    }

    @Test
    public void commandsRouteSweepEnrollSavedItemsZoomAndModes() {
        assertEquals(new Guidance.Command(Guidance.Action.SWEEP, ""), Guidance.command("Sweep the room"));
        assertEquals(new Guidance.Command(Guidance.Action.SWEEP, "kitchen"), Guidance.command("Sweep the kitchen"));
        assertEquals(new Guidance.Command(Guidance.Action.ENROLL, "black wallet"), Guidance.command("Enroll my black wallet"));
        assertEquals(new Guidance.Command(Guidance.Action.SAVED_ITEMS, ""), Guidance.command("What have you seen?"));
        assertEquals(new Guidance.Command(Guidance.Action.ZOOM_IN, ""), Guidance.command("Zoom in"));
        assertEquals(new Guidance.Command(Guidance.Action.ZOOM_OUT, ""), Guidance.command("Zoom out"));
        assertEquals(new Guidance.Command(Guidance.Action.ZOOM_RESET, ""), Guidance.command("Reset zoom"));
        assertEquals(new Guidance.Command(Guidance.Action.MODE_OFFLINE, ""), Guidance.command("Offline mode"));
        assertEquals(new Guidance.Command(Guidance.Action.MODE_AUTO, ""), Guidance.command("Auto mode"));
    }

    @Test
    public void handsFreeOnlyUsesTheTopExplicitCommand() {
        assertEquals(Guidance.Action.NONE,
                Guidance.voiceCommand(List.of("wallet", "stop searching"), false).action());
        assertEquals(Guidance.Action.NONE,
                Guidance.voiceCommand(List.of("find my"), false).action());
        assertEquals(new Guidance.Command(Guidance.Action.FIND, "wallet"),
                Guidance.voiceCommand(List.of("find my wallet"), false));
        assertEquals(Guidance.Action.STOP,
                Guidance.voiceCommand(List.of("stop searching", "wallet"), false).action());
    }

    @Test
    public void manualVoiceAcceptsItemNamesAndUsefulSearchAlternatives() {
        assertEquals(new Guidance.Command(Guidance.Action.FIND, "wallet"),
                Guidance.voiceCommand(List.of("wallet", "stop searching"), true));
        assertEquals(new Guidance.Command(Guidance.Action.FIND, "keys"),
                Guidance.voiceCommand(List.of("find my", "find my keys"), true));
        assertEquals(Guidance.Action.NONE,
                Guidance.voiceCommand(List.of("find my"), true).action());
        assertEquals(Guidance.Action.REPEAT,
                Guidance.voiceCommand(List.of("repeat guidance"), true).action());
        assertEquals(Guidance.Action.HELP,
                Guidance.voiceCommand(List.of("what can I say"), true).action());
    }

    @Test
    public void cameraDirectionsHandleCornersAndTheInclusiveCenterBand() {
        assertEquals("left and down", Guidance.direction(.2, .8));
        assertEquals("right and up", Guidance.direction(.9, .1));
        assertEquals("up", Guidance.direction(.5, .2));
        assertEquals("", Guidance.direction(.35, .65));
        assertEquals("", Guidance.direction(.65, .35));
    }

    @Test
    public void smartZoomTargetsSmallObjectsAndStepsBackWhenClose() {
        assertTrue(Guidance.isSmallObject("house keys"));
        assertTrue(Guidance.isSmallObject("pill bottle"));
        assertFalse(Guidance.isSmallObject("backpack"));

        // Zooms in when searching for keys and not_found twice
        assertEquals(1.85f, Guidance.nextSmartZoom("keys", true, false, 1.0f, 4.0f, false, 0, 0, null, 2), 0.01f);
        // Cycles back out after sustained misses at zoomed level
        assertEquals(1.0f, Guidance.nextSmartZoom("keys", true, false, 1.85f, 4.0f, false, 0, 0, null, 4), 0.01f);
        // Zooms in on tiny centered detection
        assertEquals(1.85f, Guidance.nextSmartZoom("mug", true, false, 1.0f, 4.0f, true, 0.5, 0.5, new float[]{0.48f, 0.48f, 0.52f, 0.52f}, 0), 0.01f);
        // Zooms back out if box fills a large portion of the frame
        assertEquals(1.0f, Guidance.nextSmartZoom("keys", true, false, 1.85f, 4.0f, true, 0.5, 0.5, new float[]{0.2f, 0.2f, 0.7f, 0.7f}, 0), 0.01f);
        // Respects manual override
        assertEquals(2.5f, Guidance.nextSmartZoom("keys", true, true, 2.5f, 4.0f, false, 0, 0, null, 5), 0.01f);
    }

    @Test
    public void adaptiveScanCadenceRespondsToModeAimingAndPanning() {
        long offCenterOffline = Guidance.nextScanDelayMs(true, false, "found", false, 0, false, 120);
        long centeredOffline = Guidance.nextScanDelayMs(true, false, "found", true, 0, false, 120);
        assertTrue(offCenterOffline < centeredOffline);

        long pannedMiss = Guidance.nextScanDelayMs(false, false, "not_found", false, 4, true, 200);
        long stillMiss = Guidance.nextScanDelayMs(false, false, "not_found", false, 4, false, 200);
        assertTrue(pannedMiss < stillMiss);

        long sweepFast = Guidance.nextScanDelayMs(true, true, "ok", false, 0, true, 150);
        assertTrue(sweepFast <= 600);
    }
}
