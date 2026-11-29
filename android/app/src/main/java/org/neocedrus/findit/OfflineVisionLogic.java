package org.neocedrus.findit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java vision preprocessing, color matching, NMS, context matching, and visual-signature
 * similarity shared by Android on-device inference and JVM unit tests.
 */
final class OfflineVisionLogic {
    static final int MODEL_INPUT_SIZE = 416;
    static final float MIN_CONFIDENCE = 0.20f;
    static final float MIN_SWEEP_CONFIDENCE = 0.25f;
    static final float NMS_IOU = 0.50f;
    static final float SWEEP_NMS_IOU = 0.55f;
    static final float MIN_COLOR_COVERAGE = 0.06f;
    static final int SIGNATURE_LENGTH = 33;

    record ColorSpec(String name, String shade) {}

    record TargetSpec(String prompt, ColorSpec color) {}

    record LetterboxTransform(float scale, int padX, int padY, int srcWidth, int srcHeight, int modelSize) {
        float[] toNormalizedBox(float cx, float cy, float w, float h) {
            float x1 = ((cx - w / 2f) - padX) / scale / srcWidth;
            float y1 = ((cy - h / 2f) - padY) / scale / srcHeight;
            float x2 = ((cx + w / 2f) - padX) / scale / srcWidth;
            float y2 = ((cy + h / 2f) - padY) / scale / srcHeight;
            x1 = Math.max(0f, Math.min(1f, x1));
            y1 = Math.max(0f, Math.min(1f, y1));
            x2 = Math.max(0f, Math.min(1f, x2));
            y2 = Math.max(0f, Math.min(1f, y2));
            if (x2 <= x1 || y2 <= y1) return null;
            return new float[]{x1, y1, x2, y2};
        }
    }

    record Detection(String label, int classId, float[] box, float confidence) {
        float centerX() { return (box[0] + box[2]) / 2f; }
        float centerY() { return (box[1] + box[3]) / 2f; }
        float area() { return Math.max(0f, (box[2] - box[0]) * (box[3] - box[1])); }
    }

    private static final Pattern WORD_PATTERN = Pattern.compile("[a-z]+");
    private static final Map<String, ColorSpec> COLORS = new HashMap<>();
    private static final Set<String> COLOR_MODIFIERS = Set.of("dark", "light", "bright", "pale");
    private static final Set<String> STOP_WORDS = Set.of("a", "an", "the", "my", "and", "please");
    private static final Map<String, List<String>> PROMPT_ALIASES = new LinkedHashMap<>();
    private static final Map<String, String> SURFACE_ANCHORS = new LinkedHashMap<>();
    private static final Set<String> LANDMARK_ANCHORS = Set.of(
            "laptop", "keyboard", "monitor", "tv", "lamp",
            "sink", "microwave", "door", "window", "mug", "book"
    );
    private static final Map<String, float[]> HUE_RANGES = new HashMap<>();

    static {
        COLORS.put("black", new ColorSpec("neutral", "black"));
        COLORS.put("charcoal", new ColorSpec("neutral", "black"));
        COLORS.put("white", new ColorSpec("neutral", "white"));
        COLORS.put("cream", new ColorSpec("neutral", "white"));
        COLORS.put("ivory", new ColorSpec("neutral", "white"));
        COLORS.put("gray", new ColorSpec("neutral", "gray"));
        COLORS.put("grey", new ColorSpec("neutral", "gray"));
        COLORS.put("silver", new ColorSpec("neutral", "gray"));
        COLORS.put("red", new ColorSpec("red", ""));
        COLORS.put("crimson", new ColorSpec("red", ""));
        COLORS.put("maroon", new ColorSpec("red", "dark"));
        COLORS.put("burgundy", new ColorSpec("red", "dark"));
        COLORS.put("orange", new ColorSpec("orange", ""));
        COLORS.put("yellow", new ColorSpec("yellow", ""));
        COLORS.put("gold", new ColorSpec("yellow", ""));
        COLORS.put("green", new ColorSpec("green", ""));
        COLORS.put("olive", new ColorSpec("green", "dark"));
        COLORS.put("blue", new ColorSpec("blue", ""));
        COLORS.put("navy", new ColorSpec("blue", "dark"));
        COLORS.put("purple", new ColorSpec("purple", ""));
        COLORS.put("violet", new ColorSpec("purple", ""));
        COLORS.put("pink", new ColorSpec("pink", ""));
        COLORS.put("magenta", new ColorSpec("pink", ""));
        COLORS.put("brown", new ColorSpec("brown", ""));
        COLORS.put("tan", new ColorSpec("tan", ""));
        COLORS.put("beige", new ColorSpec("tan", ""));
        COLORS.put("khaki", new ColorSpec("tan", ""));
        COLORS.put("teal", new ColorSpec("teal", ""));
        COLORS.put("cyan", new ColorSpec("teal", ""));
        COLORS.put("turquoise", new ColorSpec("teal", ""));

        HUE_RANGES.put("orange", new float[]{12f, 38f});
        HUE_RANGES.put("yellow", new float[]{38f, 68f});
        HUE_RANGES.put("green", new float[]{68f, 165f});
        HUE_RANGES.put("teal", new float[]{165f, 195f});
        HUE_RANGES.put("blue", new float[]{195f, 260f});
        HUE_RANGES.put("purple", new float[]{260f, 300f});
        HUE_RANGES.put("pink", new float[]{300f, 348f});
        HUE_RANGES.put("brown", new float[]{8f, 40f});
        HUE_RANGES.put("tan", new float[]{22f, 65f});

        PROMPT_ALIASES.put("key", List.of("keys", "keychain"));
        PROMPT_ALIASES.put("keys", List.of("keychain"));
        PROMPT_ALIASES.put("glasses", List.of("sunglasses"));
        PROMPT_ALIASES.put("eyeglasses", List.of("glasses", "sunglasses"));
        PROMPT_ALIASES.put("spectacles", List.of("glasses", "sunglasses"));
        PROMPT_ALIASES.put("sunglasses", List.of("glasses"));
        PROMPT_ALIASES.put("wallet", List.of("purse", "id card", "credit card"));
        PROMPT_ALIASES.put("billfold", List.of("wallet", "purse"));
        PROMPT_ALIASES.put("cardholder", List.of("wallet", "id card"));
        PROMPT_ALIASES.put("purse", List.of("wallet", "handbag", "bag"));
        PROMPT_ALIASES.put("mug", List.of("cup"));
        PROMPT_ALIASES.put("cup", List.of("mug"));
        PROMPT_ALIASES.put("tumbler", List.of("cup", "water bottle"));
        PROMPT_ALIASES.put("phone", List.of("cell phone"));
        PROMPT_ALIASES.put("cell phone", List.of("phone"));
        PROMPT_ALIASES.put("smartphone", List.of("phone", "cell phone"));
        PROMPT_ALIASES.put("mobile phone", List.of("phone", "cell phone"));
        PROMPT_ALIASES.put("remote", List.of("remote control"));
        PROMPT_ALIASES.put("tv remote", List.of("remote control"));
        PROMPT_ALIASES.put("remote control", List.of("remote control"));
        PROMPT_ALIASES.put("earbuds", List.of("headphones"));
        PROMPT_ALIASES.put("airpods", List.of("earbuds", "headphones"));
        PROMPT_ALIASES.put("earphones", List.of("earbuds", "headphones"));
        PROMPT_ALIASES.put("headphones", List.of("earbuds"));
        PROMPT_ALIASES.put("headset", List.of("headphones"));
        PROMPT_ALIASES.put("charger", List.of("cable"));
        PROMPT_ALIASES.put("charging cable", List.of("charger", "cable"));
        PROMPT_ALIASES.put("usb cable", List.of("cable", "charger"));
        PROMPT_ALIASES.put("cord", List.of("cable", "charger"));
        PROMPT_ALIASES.put("bottle", List.of("water bottle", "pill bottle"));
        PROMPT_ALIASES.put("water bottle", List.of("bottle"));
        PROMPT_ALIASES.put("thermos", List.of("water bottle", "bottle"));
        PROMPT_ALIASES.put("flask", List.of("water bottle", "bottle"));
        PROMPT_ALIASES.put("watch", List.of("clock"));
        PROMPT_ALIASES.put("wristwatch", List.of("watch"));
        PROMPT_ALIASES.put("smartwatch", List.of("watch"));
        PROMPT_ALIASES.put("cane", List.of("cane"));
        PROMPT_ALIASES.put("walking stick", List.of("cane"));
        PROMPT_ALIASES.put("pill bottle", List.of("bottle"));
        PROMPT_ALIASES.put("medicine", List.of("pill bottle", "bottle"));
        PROMPT_ALIASES.put("medication", List.of("pill bottle", "bottle"));
        PROMPT_ALIASES.put("medicine bottle", List.of("pill bottle", "bottle"));
        PROMPT_ALIASES.put("backpack", List.of("bag", "handbag"));
        PROMPT_ALIASES.put("rucksack", List.of("backpack", "bag"));
        PROMPT_ALIASES.put("bag", List.of("handbag", "backpack", "purse"));
        PROMPT_ALIASES.put("tote bag", List.of("bag", "handbag"));
        PROMPT_ALIASES.put("laptop", List.of("tablet"));
        PROMPT_ALIASES.put("computer", List.of("laptop", "monitor"));
        PROMPT_ALIASES.put("ipad", List.of("tablet"));
        PROMPT_ALIASES.put("shoe", List.of("shoe"));
        PROMPT_ALIASES.put("shoes", List.of("shoe"));
        PROMPT_ALIASES.put("sneaker", List.of("shoe"));
        PROMPT_ALIASES.put("sneakers", List.of("shoe"));
        PROMPT_ALIASES.put("hat", List.of("cap"));
        PROMPT_ALIASES.put("beanie", List.of("hat", "cap"));
        PROMPT_ALIASES.put("coat", List.of("jacket"));
        PROMPT_ALIASES.put("jacket", List.of("coat"));
        PROMPT_ALIASES.put("card", List.of("id card", "credit card", "wallet"));
        PROMPT_ALIASES.put("umbrella", List.of("umbrella"));
        PROMPT_ALIASES.put("sofa", List.of("couch"));

        SURFACE_ANCHORS.put("desk", "desk");
        SURFACE_ANCHORS.put("nightstand", "nightstand");
        SURFACE_ANCHORS.put("counter", "counter");
        SURFACE_ANCHORS.put("kitchen counter", "counter");
        SURFACE_ANCHORS.put("shelf", "shelf");
        SURFACE_ANCHORS.put("bookshelf", "shelf");
        SURFACE_ANCHORS.put("couch", "couch");
        SURFACE_ANCHORS.put("sofa", "couch");
        SURFACE_ANCHORS.put("bed", "bed");
        SURFACE_ANCHORS.put("chair", "chair");
        SURFACE_ANCHORS.put("table", "table");
        SURFACE_ANCHORS.put("floor", "floor");
    }

    private OfflineVisionLogic() {}

    static TargetSpec parseTarget(String target) {
        if (target == null) return new TargetSpec(null, null);
        List<String> words = new ArrayList<>();
        Matcher matcher = WORD_PATTERN.matcher(target.toLowerCase(Locale.ROOT));
        while (matcher.find()) words.add(matcher.group());

        ColorSpec color = null;
        List<String> objectWords = new ArrayList<>();
        int index = 0;
        while (index < words.size()) {
            String word = words.get(index);
            if (color == null && COLOR_MODIFIERS.contains(word)
                    && index + 1 < words.size() && COLORS.containsKey(words.get(index + 1))) {
                ColorSpec base = COLORS.get(words.get(index + 1));
                String shade = !base.shade().isEmpty() ? base.shade()
                        : (word.equals("dark") ? "dark" : (word.equals("light") || word.equals("pale") ? "light" : ""));
                color = new ColorSpec(base.name(), shade);
                index += 2;
                continue;
            }
            if (color == null && COLORS.containsKey(word)) {
                color = COLORS.get(word);
                index++;
                continue;
            }
            if (STOP_WORDS.contains(word) || COLORS.containsKey(word)) {
                index++;
                continue;
            }
            objectWords.add(word);
            index++;
        }
        String prompt = objectWords.isEmpty() ? null : String.join(" ", objectWords);
        return new TargetSpec(prompt, color);
    }

    static List<String> matchLabels(String target, List<String> modelLabels) {
        TargetSpec spec = parseTarget(target);
        if (spec.prompt() == null) return List.of();
        String prompt = spec.prompt();
        Set<String> labelSet = new LinkedHashSet<>(modelLabels);
        Set<String> candidates = new LinkedHashSet<>();

        if (labelSet.contains(prompt)) candidates.add(prompt);
        for (Map.Entry<String, List<String>> entry : PROMPT_ALIASES.entrySet()) {
            String key = entry.getKey();
            if (prompt.equals(key) || prompt.endsWith(" " + key)) {
                if (labelSet.contains(key)) candidates.add(key);
                for (String alias : entry.getValue()) {
                    if (labelSet.contains(alias)) candidates.add(alias);
                }
            }
        }
        // Fallback word-level match (e.g. "coffee mug" -> "mug", "car keys" -> "keys")
        for (String label : modelLabels) {
            if (prompt.equals(label) || prompt.endsWith(" " + label) || prompt.contains(label)) {
                candidates.add(label);
            }
        }
        return new ArrayList<>(candidates);
    }

    static boolean isFrameUnclear(int[] argb, int width, int height) {
        if (argb == null || width < 8 || height < 8 || argb.length < width * height) return true;
        int step = Math.max(1, Math.max(width, height) / 96);
        int sw = Math.max(8, (width + step - 1) / step);
        int sh = Math.max(8, (height + step - 1) / step);
        float[] luma = new float[sw * sh];
        int darkCount = 0;
        int brightCount = 0;
        double sum = 0;
        double sumSq = 0;
        int n = 0;
        for (int sy = 0; sy < sh; sy++) {
            int py = Math.min(height - 1, sy * step);
            for (int sx = 0; sx < sw; sx++) {
                int px = Math.min(width - 1, sx * step);
                int c = argb[py * width + px];
                int r = (c >> 16) & 0xff;
                int g = (c >> 8) & 0xff;
                int b = c & 0xff;
                float y = 0.299f * r + 0.587f * g + 0.114f * b;
                luma[sy * sw + sx] = y;
                if (y < 51f) darkCount++;
                if (y > 248f) brightCount++;
                sum += y;
                sumSq += y * y;
                n++;
            }
        }
        if (n == 0) return true;
        double mean = sum / n;
        if ((double) darkCount / n >= 0.95 || mean < 22.0) return true;
        double var = Math.max(0.0, (sumSq / n) - mean * mean);
        double std = Math.sqrt(var);

        double lapSum = 0;
        double lapSq = 0;
        int lapN = 0;
        for (int sy = 1; sy < sh - 1; sy++) {
            for (int sx = 1; sx < sw - 1; sx++) {
                float lap = -4f * luma[sy * sw + sx]
                        + luma[(sy - 1) * sw + sx] + luma[(sy + 1) * sw + sx]
                        + luma[sy * sw + (sx - 1)] + luma[sy * sw + (sx + 1)];
                lapSum += lap;
                lapSq += lap * lap;
                lapN++;
            }
        }
        double lapMean = lapN > 0 ? lapSum / lapN : 0.0;
        double lapVar = lapN > 0 ? Math.max(0.0, (lapSq / lapN) - lapMean * lapMean) : 0.0;
        if (lapVar < 2.5 && std < 6.0) return true;
        return (double) brightCount / n >= 0.98 && lapVar < 4.0;
    }

    static LetterboxTransform preprocessLetterbox(int[] argb, int srcW, int srcH, int modelSize, float[] dstNchw) {
        float scale = Math.min((float) modelSize / srcW, (float) modelSize / srcH);
        int nw = Math.max(1, Math.round(srcW * scale));
        int nh = Math.max(1, Math.round(srcH * scale));
        int padX = (modelSize - nw) / 2;
        int padY = (modelSize - nh) / 2;

        // Check average brightness for gentle low-light gamma lift matching server _enhance_low_light.
        double meanLuma = 0;
        int samples = 0;
        int stride = Math.max(1, (srcW * srcH) / 1024);
        for (int i = 0; i < srcW * srcH; i += stride) {
            int c = argb[i];
            meanLuma += 0.299 * ((c >> 16) & 0xff) + 0.587 * ((c >> 8) & 0xff) + 0.114 * (c & 0xff);
            samples++;
        }
        boolean lowLight = samples > 0 && (meanLuma / samples) < 85.0;

        float padVal = 114f / 255f;
        Arrays.fill(dstNchw, padVal);
        int plane = modelSize * modelSize;

        for (int y = 0; y < nh; y++) {
            int sy = Math.min(srcH - 1, (int) (y / scale));
            int dy = y + padY;
            for (int x = 0; x < nw; x++) {
                int sx = Math.min(srcW - 1, (int) (x / scale));
                int dx = x + padX;
                int c = argb[sy * srcW + sx];
                float r = ((c >> 16) & 0xff) / 255f;
                float g = ((c >> 8) & 0xff) / 255f;
                float b = (c & 0xff) / 255f;
                if (lowLight) {
                    r = (float) Math.pow(r, 0.72);
                    g = (float) Math.pow(g, 0.72);
                    b = (float) Math.pow(b, 0.72);
                }
                int idx = dy * modelSize + dx;
                dstNchw[idx] = r;
                dstNchw[plane + idx] = g;
                dstNchw[2 * plane + idx] = b;
            }
        }
        return new LetterboxTransform(scale, padX, padY, srcW, srcH, modelSize);
    }

    static List<Detection> decodeAndNms(
            float[][] output,
            List<String> labels,
            LetterboxTransform tx,
            float minConfidence,
            float iouThreshold
    ) {
        if (output == null || output.length < 5 || output[0].length == 0) return List.of();
        int channels = output.length;
        int anchors = output[0].length;
        int numClasses = Math.min(labels.size(), channels - 4);
        if (numClasses <= 0) return List.of();
        List<Detection> candidates = new ArrayList<>();
        for (int a = 0; a < anchors; a++) {
            int bestCls = -1;
            float bestConf = minConfidence;
            for (int c = 0; c < numClasses; c++) {
                float score = output[4 + c][a];
                if (score > bestConf) {
                    bestConf = score;
                    bestCls = c;
                }
            }
            if (bestCls < 0) continue;
            float cx = output[0][a];
            float cy = output[1][a];
            float w = output[2][a];
            float h = output[3][a];
            float[] normBox = tx.toNormalizedBox(cx, cy, w, h);
            if (normBox == null) continue;
            candidates.add(new Detection(labels.get(bestCls), bestCls, normBox, bestConf));
        }
        candidates.sort((a, b) -> Float.compare(b.confidence(), a.confidence()));

        List<Detection> kept = new ArrayList<>();
        for (Detection cand : candidates) {
            boolean suppressed = false;
            for (Detection prev : kept) {
                if (prev.classId() == cand.classId() && boxIoU(prev.box(), cand.box()) > iouThreshold) {
                    suppressed = true;
                    break;
                }
            }
            if (!suppressed) {
                kept.add(cand);
                if (kept.size() >= 60) break;
            }
        }
        return kept;
    }

    static float boxIoU(float[] a, float[] b) {
        float ix1 = Math.max(a[0], b[0]);
        float iy1 = Math.max(a[1], b[1]);
        float ix2 = Math.min(a[2], b[2]);
        float iy2 = Math.min(a[3], b[3]);
        if (ix2 <= ix1 || iy2 <= iy1) return 0f;
        float inter = (ix2 - ix1) * (iy2 - iy1);
        float areaA = Math.max(1e-6f, (a[2] - a[0]) * (a[3] - a[1]));
        float areaB = Math.max(1e-6f, (b[2] - b[0]) * (b[3] - b[1]));
        return inter / (areaA + areaB - inter);
    }

    static float colorCoverage(int[] argb, int width, int height, float[] box, ColorSpec color) {
        if (color == null) return 1f;
        int x1 = Math.max(0, Math.min(width - 1, (int) (box[0] * width)));
        int y1 = Math.max(0, Math.min(height - 1, (int) (box[1] * height)));
        int x2 = Math.max(x1 + 1, Math.min(width, (int) Math.ceil(box[2] * width)));
        int y2 = Math.max(y1 + 1, Math.min(height, (int) Math.ceil(box[3] * height)));
        int bw = x2 - x1;
        int bh = y2 - y1;
        int stepX = Math.max(1, bw / 48);
        int stepY = Math.max(1, bh / 48);

        int fullMatches = 0;
        int fullTotal = 0;
        int innerMatches = 0;
        int innerTotal = 0;
        int innerX1 = x1 + bw / 5;
        int innerX2 = x2 - bw / 5;
        int innerY1 = y1 + bh / 5;
        int innerY2 = y2 - bh / 5;

        for (int y = y1; y < y2; y += stepY) {
            for (int x = x1; x < x2; x += stepX) {
                boolean matched = matchesColorPixel(argb[y * width + x], color);
                fullTotal++;
                if (matched) fullMatches++;
                if (bw >= 5 && bh >= 5 && x >= innerX1 && x < innerX2 && y >= innerY1 && y < innerY2) {
                    innerTotal++;
                    if (matched) innerMatches++;
                }
            }
        }
        if (fullTotal == 0) return 0f;
        float fullCov = (float) fullMatches / fullTotal;
        if (innerTotal > 0) {
            float innerCov = (float) innerMatches / innerTotal;
            return 0.30f * fullCov + 0.70f * innerCov;
        }
        return fullCov;
    }

    private static boolean matchesColorPixel(int rgb, ColorSpec color) {
        float r = ((rgb >> 16) & 0xff) / 255f;
        float g = ((rgb >> 8) & 0xff) / 255f;
        float b = (rgb & 0xff) / 255f;
        float max = Math.max(r, Math.max(g, b));
        float min = Math.min(r, Math.min(g, b));
        float delta = max - min;
        float v = max * 255f;
        float s = max > 1e-6f ? (delta / max) * 255f : 0f;

        if ("neutral".equals(color.name())) {
            if ("black".equals(color.shade())) return v <= 82f && s <= 150f;
            if ("white".equals(color.shade())) return v >= 195f && s <= 70f;
            return v >= 70f && v <= 210f && s <= 70f;
        }

        float hue = 0f;
        if (delta > 1e-6f) {
            if (max == r) hue = 60f * (((g - b) / delta) % 6f);
            else if (max == g) hue = 60f * (((b - r) / delta) + 2f);
            else hue = 60f * (((r - g) / delta) + 4f);
            if (hue < 0f) hue += 360f;
        }
        boolean hueMatch;
        if ("red".equals(color.name())) {
            hueMatch = hue <= 14f || hue >= 346f;
        } else {
            float[] range = HUE_RANGES.get(color.name());
            if (range == null) return false;
            hueMatch = hue >= range[0] && hue <= range[1];
        }
        if (!hueMatch) return false;
        if ("brown".equals(color.name()) || "tan".equals(color.name())) {
            return s >= 35f && v >= 35f && v <= 195f;
        }
        if ("dark".equals(color.shade())) return s >= 45f && v >= 25f && v <= 160f;
        if ("light".equals(color.shade())) return s >= 35f && v >= 110f;
        return s >= 60f && v >= 50f;
    }

    static float[] computeVisualSignature(int[] argb, int width, int height, float[] box) {
        float[] sig = new float[SIGNATURE_LENGTH];
        if (argb == null || width <= 0 || height <= 0 || box == null || box.length != 4) return sig;
        int x1 = Math.max(0, Math.min(width - 1, (int) (box[0] * width)));
        int y1 = Math.max(0, Math.min(height - 1, (int) (box[1] * height)));
        int x2 = Math.max(x1 + 1, Math.min(width, (int) Math.ceil(box[2] * width)));
        int y2 = Math.max(y1 + 1, Math.min(height, (int) Math.ceil(box[3] * height)));
        int bw = x2 - x1;
        int bh = y2 - y1;
        int stepX = Math.max(1, bw / 32);
        int stepY = Math.max(1, bh / 32);

        // Bins 0..17: chromatic hue histogram; 18..20: achromatic dark/mid/bright; 21..32: 2x2 spatial RGB averages.
        int total = 0;
        int[] qCount = new int[4];
        float[] qR = new float[4];
        float[] qG = new float[4];
        float[] qB = new float[4];
        for (int y = y1; y < y2; y += stepY) {
            int qy = (y - y1) * 2 >= bh ? 1 : 0;
            for (int x = x1; x < x2; x += stepX) {
                int qx = (x - x1) * 2 >= bw ? 1 : 0;
                int q = qy * 2 + qx;
                int c = argb[y * width + x];
                float r = ((c >> 16) & 0xff) / 255f;
                float g = ((c >> 8) & 0xff) / 255f;
                float b = (c & 0xff) / 255f;
                float max = Math.max(r, Math.max(g, b));
                float min = Math.min(r, Math.min(g, b));
                float delta = max - min;
                float sat = max > 1e-6f ? delta / max : 0f;
                float val = max;
                if (sat >= 0.16f && val >= 0.12f) {
                    float hue;
                    if (max == r) hue = 60f * (((g - b) / delta) % 6f);
                    else if (max == g) hue = 60f * (((b - r) / delta) + 2f);
                    else hue = 60f * (((r - g) / delta) + 4f);
                    if (hue < 0f) hue += 360f;
                    int hBin = Math.min(17, Math.max(0, (int) (hue / 20f)));
                    sig[hBin] += 2.0f;
                } else {
                    int nBin = val < 0.32f ? 18 : (val < 0.72f ? 19 : 20);
                    sig[nBin] += 1.5f;
                }
                qR[q] += r;
                qG[q] += g;
                qB[q] += b;
                qCount[q]++;
                total++;
            }
        }
        if (total > 0) {
            for (int i = 0; i < 21; i++) sig[i] /= total;
            for (int q = 0; q < 4; q++) {
                if (qCount[q] > 0) {
                    int base = 21 + q * 3;
                    sig[base] = (qR[q] / qCount[q]) * 0.45f;
                    sig[base + 1] = (qG[q] / qCount[q]) * 0.45f;
                    sig[base + 2] = (qB[q] / qCount[q]) * 0.45f;
                }
            }
        }

        double norm = 0;
        for (float v : sig) norm += v * v;
        float inv = norm > 1e-9 ? (float) (1.0 / Math.sqrt(norm)) : 0f;
        if (inv > 0f) {
            for (int i = 0; i < sig.length; i++) sig[i] *= inv;
        }
        return sig;
    }

    static float signatureSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) return 0f;
        double dot = 0;
        for (int i = 0; i < a.length; i++) dot += a[i] * b[i];
        return (float) Math.max(0.0, Math.min(1.0, dot));
    }

    static String describeContext(float[] targetBox, List<Detection> detections) {
        float cx = (targetBox[0] + targetBox[2]) / 2f;
        float cy = (targetBox[1] + targetBox[3]) / 2f;
        float tArea = Math.max(1e-6f, (targetBox[2] - targetBox[0]) * (targetBox[3] - targetBox[1]));

        float bestSurfaceRank = -1f;
        String bestSurface = null;
        float bestLandmarkRank = -1f;
        String bestLandmark = null;

        for (Detection d : detections) {
            String label = d.label();
            boolean isSurface = SURFACE_ANCHORS.containsKey(label);
            boolean isLandmark = LANDMARK_ANCHORS.contains(label);
            if (!isSurface && !isLandmark) continue;
            if (d.confidence() < 0.25f || boxIoU(targetBox, d.box()) > 0.72f) continue;

            float[] abox = d.box();
            float aw = Math.max(1e-4f, abox[2] - abox[0]);
            float ah = Math.max(1e-4f, abox[3] - abox[1]);
            float aArea = aw * ah;
            if (isSurface) {
                String surfaceName = SURFACE_ANCHORS.get(label);
                boolean horizOk = (abox[0] - 0.05f * aw) <= cx && cx <= (abox[2] + 0.05f * aw);
                boolean vertOk = (abox[1] - 0.15f * ah) <= cy && cy <= (abox[3] + 0.05f * ah);
                if (horizOk && vertOk && aArea >= tArea * 1.8f) {
                    float specificity = (!"table".equals(surfaceName) && !"floor".equals(surfaceName)) ? 1.15f : 1.0f;
                    float rank = d.confidence() * specificity;
                    if (rank > bestSurfaceRank) {
                        bestSurfaceRank = rank;
                        bestSurface = "on the " + surfaceName;
                    }
                }
            } else {
                float acx = (abox[0] + abox[2]) / 2f;
                float acy = (abox[1] + abox[3]) / 2f;
                float dist = (float) Math.hypot(cx - acx, cy - acy);
                if (dist <= 0.35f) {
                    float rank = d.confidence() / Math.max(0.08f, dist);
                    if (rank > bestLandmarkRank) {
                        bestLandmarkRank = rank;
                        bestLandmark = "by the " + label;
                    }
                }
            }
        }
        return bestSurface != null ? bestSurface : bestLandmark;
    }

    static VisionClient.Observation selectTargetObservation(
            List<Detection> detections,
            int[] argb,
            int width,
            int height,
            String target,
            List<String> modelLabels,
            float[] enrolledSignature,
            String enrolledName
    ) {
        TargetSpec spec = parseTarget(target);
        List<String> matchedLabels = matchLabels(target, modelLabels);
        Set<String> labelSet = new HashSet<>(matchedLabels);
        boolean hasEnrolledSig = enrolledSignature != null && enrolledSignature.length == SIGNATURE_LENGTH;
        if (labelSet.isEmpty() && !hasEnrolledSig) {
            return new VisionClient.Observation("not_found", 0, 0, "", null, 0, "");
        }

        double bestScore = 0;
        Detection best = null;
        for (Detection d : detections) {
            if (d.area() < 0.0003f && d.confidence() < 0.30f) continue;
            boolean directMatch = labelSet.contains(d.label());
            if (!directMatch && (!hasEnrolledSig || SURFACE_ANCHORS.containsKey(d.label()))) continue;

            float coverage = spec.color() != null ? colorCoverage(argb, width, height, d.box(), spec.color()) : 1f;
            if (spec.color() != null && coverage < MIN_COLOR_COVERAGE) continue;

            double simScore = 1.0;
            if (hasEnrolledSig) {
                float[] candSig = computeVisualSignature(argb, width, height, d.box());
                float sim = signatureSimilarity(enrolledSignature, candSig);
                if (!directMatch && sim < 0.72f) continue;
                simScore = (directMatch ? 0.65 : 0.45) + 0.55 * sim;
            }
            double promptWeight = directMatch && !matchedLabels.isEmpty() && d.label().equals(matchedLabels.get(0)) ? 1.0 : 0.94;
            double score = d.confidence() * promptWeight * simScore * (spec.color() != null ? (0.60 + 0.40 * coverage) : 1.0);
            if (score > bestScore) {
                bestScore = score;
                best = d;
            }
        }
        if (best == null) {
            return new VisionClient.Observation("not_found", 0, 0, "", null, 0, "");
        }
        String ctx = describeContext(best.box(), detections);
        String displayLabel = (enrolledName != null && !enrolledName.isEmpty()) ? enrolledName : best.label();
        return new VisionClient.Observation(
                "found",
                best.centerX(),
                best.centerY(),
                ctx == null ? "" : ctx,
                best.box(),
                best.confidence(),
                displayLabel
        );
    }

    static VisionClient.SweepResult buildSweepResult(
            List<Detection> detections,
            String room,
            Set<String> belongingLabels,
            Map<String, float[]> enrolledSignatures,
            int[] argb,
            int width,
            int height
    ) {
        List<Detection> belongings = new ArrayList<>();
        for (Detection d : detections) {
            if (!belongingLabels.contains(d.label())) continue;
            if (d.confidence() < MIN_SWEEP_CONFIDENCE) continue;
            if (d.area() < 0.0005f && d.confidence() < 0.30f) continue;
            belongings.add(d);
        }
        belongings.sort((a, b) -> Float.compare(b.confidence(), a.confidence()));

        List<Detection> kept = new ArrayList<>();
        for (Detection cand : belongings) {
            boolean suppressed = false;
            for (Detection prev : kept) {
                if (boxIoU(prev.box(), cand.box()) > SWEEP_NMS_IOU) {
                    suppressed = true;
                    break;
                }
            }
            if (!suppressed) {
                kept.add(cand);
                if (kept.size() >= 15) break;
            }
        }

        List<VisionClient.SweepItem> items = new ArrayList<>();
        for (Detection d : kept) {
            String label = d.label();
            boolean enrolled = false;
            if (enrolledSignatures != null && !enrolledSignatures.isEmpty() && argb != null) {
                float[] candSig = computeVisualSignature(argb, width, height, d.box());
                float bestSim = 0.78f;
                for (Map.Entry<String, float[]> entry : enrolledSignatures.entrySet()) {
                    String enrolledName = entry.getKey();
                    TargetSpec spec = parseTarget(enrolledName);
                    boolean nameCompatible = spec.prompt() != null
                            && (spec.prompt().contains(d.label()) || d.label().contains(spec.prompt()));
                    float sim = signatureSimilarity(entry.getValue(), candSig);
                    if ((nameCompatible && sim >= 0.70f) || sim >= bestSim) {
                        bestSim = sim;
                        label = enrolledName;
                        enrolled = true;
                    }
                }
            }
            String ctx = describeContext(d.box(), detections);
            items.add(new VisionClient.SweepItem(
                    label,
                    d.centerX(),
                    d.centerY(),
                    d.box(),
                    d.confidence(),
                    ctx == null ? "" : ctx,
                    enrolled
            ));
        }
        return new VisionClient.SweepResult("ok", room == null ? "" : room, items);
    }

    static float[] pickEnrollBox(List<Detection> detections, String name, List<String> labels) {
        List<String> matched = matchLabels(name, labels);
        Set<String> set = new HashSet<>(matched);
        Detection best = null;
        double bestRank = -1;
        for (Detection d : detections) {
            if (!set.isEmpty() && !set.contains(d.label())) continue;
            double dist = Math.hypot(d.centerX() - 0.5, d.centerY() - 0.5);
            double rank = d.confidence() / (0.3 + dist);
            if (rank > bestRank) {
                bestRank = rank;
                best = d;
            }
        }
        return best != null ? best.box() : new float[]{0.18f, 0.18f, 0.82f, 0.82f};
    }
}
