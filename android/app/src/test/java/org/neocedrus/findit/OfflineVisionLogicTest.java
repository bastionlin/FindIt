package org.neocedrus.findit;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public final class OfflineVisionLogicTest {
    private static int[] solidPixels(int w, int h, int rgb) {
        int[] px = new int[w * h];
        Arrays.fill(px, rgb);
        return px;
    }

    @Test
    public void targetParsingAndAliasMatchingHandleColorsAndSynonyms() {
        var spec = OfflineVisionLogic.parseTarget("my dark blue wallet");
        assertEquals("wallet", spec.prompt());
        assertEquals("blue", spec.color().name());
        assertEquals("dark", spec.color().shade());

        List<String> labels = List.of("keys", "wallet", "purse", "earbuds", "headphones", "desk");
        List<String> matched = OfflineVisionLogic.matchLabels("airpods", labels);
        assertTrue(matched.contains("earbuds"));
        assertTrue(matched.contains("headphones"));
    }

    @Test
    public void frameClarityChecksDarkAndFlatFrames() {
        assertTrue(OfflineVisionLogic.isFrameUnclear(solidPixels(64, 64, 0xFF050505), 64, 64));
        assertTrue(OfflineVisionLogic.isFrameUnclear(solidPixels(64, 64, 0xFF888888), 64, 64));

        int[] textured = solidPixels(64, 64, 0xFFFFFFFF);
        for (int y = 16; y < 48; y++) {
            for (int x = 16; x < 48; x++) {
                textured[y * 64 + x] = 0xFFD01818;
            }
        }
        assertFalse(OfflineVisionLogic.isFrameUnclear(textured, 64, 64));
    }

    @Test
    public void colorCoverageAndVisualSignatureMatchExpectedObjects() {
        int w = 100;
        int h = 100;
        int[] img = solidPixels(w, h, 0xFFFFFFFF);
        for (int y = 25; y < 75; y++) {
            for (int x = 25; x < 75; x++) {
                img[y * w + x] = 0xFFD21919;
            }
        }
        float[] box = new float[]{0.2f, 0.2f, 0.8f, 0.8f};
        float redCov = OfflineVisionLogic.colorCoverage(img, w, h, box, new OfflineVisionLogic.ColorSpec("red", ""));
        float blueCov = OfflineVisionLogic.colorCoverage(img, w, h, box, new OfflineVisionLogic.ColorSpec("blue", ""));
        assertTrue(redCov > 0.55f);
        assertTrue(blueCov < 0.02f);

        float[] redSig = OfflineVisionLogic.computeVisualSignature(img, w, h, box);
        int[] blueImg = solidPixels(w, h, 0xFFFFFFFF);
        for (int y = 25; y < 75; y++) {
            for (int x = 25; x < 75; x++) {
                blueImg[y * w + x] = 0xFF1930D2;
            }
        }
        float[] blueSig = OfflineVisionLogic.computeVisualSignature(blueImg, w, h, box);
        assertTrue(OfflineVisionLogic.signatureSimilarity(redSig, redSig) > 0.99f);
        assertTrue(OfflineVisionLogic.signatureSimilarity(redSig, blueSig) < 0.70f);
    }

    @Test
    public void decodeNmsContextAndSweepProduceNormalizedResults() {
        List<String> labels = List.of("mug", "wallet", "desk");
        var tx = new OfflineVisionLogic.LetterboxTransform(1.0f, 0, 0, 416, 416, 416);
        float[][] raw = new float[4 + labels.size()][2];
        // Anchor 0: mug inside desk
        raw[0][0] = 208f; raw[1][0] = 208f; raw[2][0] = 60f; raw[3][0] = 60f;
        raw[4][0] = 0.85f;
        // Anchor 1: large desk behind mug
        raw[0][1] = 208f; raw[1][1] = 208f; raw[2][1] = 300f; raw[3][1] = 300f;
        raw[6][1] = 0.78f;

        var detections = OfflineVisionLogic.decodeAndNms(raw, labels, tx, 0.2f, 0.5f);
        assertEquals(2, detections.size());

        int[] img = solidPixels(100, 100, 0xFFD21919);
        var obs = OfflineVisionLogic.selectTargetObservation(detections, img, 100, 100, "red mug", labels, null, "");
        assertEquals("found", obs.status());
        assertNotNull(obs.box());
        assertEquals("on the desk", obs.context());

        var sweep = OfflineVisionLogic.buildSweepResult(
                detections, "Office", Set.of("mug", "wallet"), Map.of(), img, 100, 100);
        assertEquals("ok", sweep.status());
        assertEquals("Office", sweep.room());
        assertEquals(1, sweep.items().size());
        assertEquals("mug", sweep.items().get(0).label());
        assertEquals("on the desk", sweep.items().get(0).context());
    }
}
