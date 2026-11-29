package org.neocedrus.findit;

import java.util.Locale;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

final class Guidance {
    private static final Pattern FIND_PREFIX = Pattern.compile(
            "^(?:please\\s+)?(?:can you\\s+|could you\\s+|would you\\s+)?"
                    + "(?:help me find|find me|find|search for|look for|switch to|change (?:target )?to|"
                    + "where(?:'s|’s|\\s+(?:is|are))|locate)(?:\\s+|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MEMORY_PREFIX = Pattern.compile(
            "^(?:last (?:seen|sighting)(?: of)?|where did you last see)\\s+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ENROLL_PREFIX = Pattern.compile(
            "^(?:please\\s+)?(?:enroll|remember photo(?: of)?|save photo(?: of)?|learn)(?:\\s+my|\\s+the|\\s+a|\\s+an)?\\s*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SWEEP_PREFIX = Pattern.compile(
            "^(?:please\\s+)?(?:sweep|scan)(?:\\s+(?:the\\s+)?room|\\s+(?:my|the)\\s+)?\\s*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ARTICLE = Pattern.compile("^(?:my|the|a|an)\\s+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ARTICLE_ONLY = Pattern.compile("my|the|a|an", Pattern.CASE_INSENSITIVE);
    private static final Pattern STOP_AFTER_FIND = Pattern.compile(
            "i found it(?:[,.!]?\\s+stop search(?:ing)?)?");

    private static final Set<String> SMALL_OBJECT_TERMS = Set.of(
            "key", "keys", "keychain", "earbud", "earbuds", "airpods", "earphones",
            "watch", "wristwatch", "smartwatch", "ring", "pill", "pills", "medicine",
            "medication", "card", "glasses", "eyeglasses", "sunglasses", "spectacles",
            "charger", "cable", "cord", "remote", "pen", "coin", "flash", "usb", "wallet"
    );

    enum Action {
        FIND, START, STOP, LAST_SEEN,
        SWEEP, SAVED_ITEMS, ENROLL,
        ZOOM_IN, ZOOM_OUT, ZOOM_RESET,
        MODE_OFFLINE, MODE_AUTO, REPEAT, HELP,
        NONE
    }

    record Command(Action action, String target) {}
    private static final Command NONE = new Command(Action.NONE, "");

    static Command command(String transcript) {
        return command(transcript, true);
    }

    static Command voiceCommand(List<String> alternatives, boolean manual) {
        if (alternatives == null || alternatives.isEmpty()) return NONE;
        String best = alternatives.get(0);
        Command explicit = command(best, false);
        if (!manual || explicit.action() != Action.NONE) return explicit;
        for (int i = 1; i < alternatives.size(); i++) {
            Command candidate = command(alternatives.get(i), false);
            if (candidate.action() == Action.FIND) return candidate;
        }
        return command(best, true);
    }

    private static Command command(String transcript, boolean allowItemOnly) {
        if (transcript == null) return NONE;
        String trimmed = transcript.trim().replaceAll("[.!?]+$", "")
                .replaceAll(",?\\s+please$", "").trim();
        String lower = trimmed.toLowerCase(Locale.ROOT).replaceFirst("^please\\s+", "");
        if (lower.equals("stop") || lower.equals("stop it") || lower.equals("stop searching")
                || lower.equals("stop search") || lower.equals("stop sweep")
                || lower.equals("stop sweeping") || STOP_AFTER_FIND.matcher(lower).matches()
                || lower.equals("cancel") || lower.equals("cancel search")
                || lower.equals("never mind") || lower.equals("stop finding")) {
            return new Command(Action.STOP, "");
        }
        if (lower.equals("start") || lower.equals("start search") || lower.equals("start searching")
                || lower.equals("resume") || lower.equals("resume search")) {
            return new Command(Action.START, "");
        }
        if (lower.equals("last seen") || lower.equals("last sighting")) {
            return new Command(Action.LAST_SEEN, "");
        }
        if (lower.equals("repeat") || lower.equals("repeat guidance") || lower.equals("read status")) {
            return new Command(Action.REPEAT, "");
        }
        if (lower.equals("help") || lower.equals("voice help") || lower.equals("what can i say")) {
            return new Command(Action.HELP, "");
        }
        if (lower.equals("saved items") || lower.equals("list saved items")
                || lower.equals("what have you seen") || lower.equals("what do you remember")
                || lower.equals("show saved items")) {
            return new Command(Action.SAVED_ITEMS, "");
        }
        if (lower.equals("zoom in") || lower.equals("closer")) {
            return new Command(Action.ZOOM_IN, "");
        }
        if (lower.equals("zoom out") || lower.equals("wider")) {
            return new Command(Action.ZOOM_OUT, "");
        }
        if (lower.equals("reset zoom") || lower.equals("normal zoom")) {
            return new Command(Action.ZOOM_RESET, "");
        }
        if (lower.equals("offline mode") || lower.equals("use offline mode") || lower.equals("go offline")) {
            return new Command(Action.MODE_OFFLINE, "");
        }
        if (lower.equals("auto mode") || lower.equals("online mode") || lower.equals("use server")) {
            return new Command(Action.MODE_AUTO, "");
        }
        if (lower.equals("sweep") || lower.equals("sweep room") || lower.equals("sweep the room")
                || lower.equals("scan room") || lower.equals("scan the room")
                || lower.equals("remember everything") || lower.startsWith("sweep ")
                || lower.startsWith("scan the ") || lower.startsWith("scan room ")) {
            String room = cleanObject(SWEEP_PREFIX.matcher(trimmed).replaceFirst(""));
            if (room.equalsIgnoreCase("room") || room.equalsIgnoreCase("area")) room = "";
            return new Command(Action.SWEEP, room);
        }
        if (lower.equals("enroll") || lower.equals("enroll item") || lower.startsWith("enroll ")
                || lower.startsWith("remember photo") || lower.startsWith("save photo")) {
            String item = cleanObject(ENROLL_PREFIX.matcher(trimmed).replaceFirst(""));
            if (item.equalsIgnoreCase("item") || item.equalsIgnoreCase("object")) item = "";
            return new Command(Action.ENROLL, item);
        }
        var memory = MEMORY_PREFIX.matcher(trimmed);
        if (memory.find()) {
            return new Command(Action.LAST_SEEN, cleanObject(trimmed.substring(memory.end())));
        }
        var find = FIND_PREFIX.matcher(trimmed);
        boolean hasFindPrefix = find.find();
        if (!hasFindPrefix && !allowItemOnly) return NONE;
        String target = cleanObject(hasFindPrefix ? trimmed.substring(find.end()) : trimmed);
        return target.isEmpty() || ARTICLE_ONLY.matcher(target).matches() ? NONE : new Command(Action.FIND, target);
    }

    static String cleanObject(String value) {
        String target = ARTICLE.matcher(value.trim().replaceAll("\\s+", " ")).replaceFirst("");
        if (target.length() <= 100) return target;
        int end = Character.isHighSurrogate(target.charAt(99)) ? 99 : 100;
        return target.substring(0, end).trim();
    }

    static String direction(double x, double y) {
        String horizontal = x < .35 ? "left" : x > .65 ? "right" : "";
        String vertical = y < .35 ? "up" : y > .65 ? "down" : "";
        if (horizontal.isEmpty()) return vertical;
        if (vertical.isEmpty()) return horizontal;
        return horizontal + " and " + vertical;
    }

    static boolean isSmallObject(String target) {
        if (target == null || target.isBlank()) return false;
        String[] words = target.toLowerCase(Locale.ROOT).split("[^a-z0-9]+");
        for (String w : words) {
            if (SMALL_OBJECT_TERMS.contains(w)) return true;
        }
        return false;
    }

    static float nextSmartZoom(
            String target,
            boolean smartZoomEnabled,
            boolean manualOverride,
            float currentZoom,
            float maxZoom,
            boolean found,
            double x,
            double y,
            float[] box,
            int consecutiveNotFound
    ) {
        if (!smartZoomEnabled || manualOverride || maxZoom <= 1.05f) return currentZoom;
        float zoomIn = Math.min(maxZoom, 1.85f);
        if (found) {
            float area = (box != null && box.length == 4)
                    ? Math.max(0f, (box[2] - box[0]) * (box[3] - box[1]))
                    : -1f;
            if (area > 0.16f && currentZoom > 1.15f) {
                return 1.0f;
            }
            if (area > 0f && area < 0.015f
                    && Math.abs(x - 0.5) <= 0.25 && Math.abs(y - 0.5) <= 0.25
                    && currentZoom < 1.50f) {
                return zoomIn;
            }
            return currentZoom;
        }
        if (isSmallObject(target)) {
            if (currentZoom < 1.30f && consecutiveNotFound >= 2) {
                return zoomIn;
            }
            if (currentZoom >= 1.55f && consecutiveNotFound >= 4) {
                return 1.0f;
            }
        } else if (currentZoom > 1.25f && consecutiveNotFound >= 3) {
            return 1.0f;
        }
        return currentZoom;
    }

    static long nextScanDelayMs(
            boolean offlineMode,
            boolean sweepMode,
            String status,
            boolean centered,
            int consecutiveNotFound,
            boolean phonePanned,
            long lastRoundTripMs
    ) {
        long rtt = Math.max(0L, lastRoundTripMs);
        if (sweepMode) {
            if (offlineMode) return phonePanned ? 450L : 750L;
            long base = phonePanned ? 750L : 1150L;
            return Math.max(650L, Math.min(1800L, base + rtt / 4));
        }
        if ("found".equals(status)) {
            if (!centered) {
                return offlineMode ? 420L : Math.max(600L, Math.min(1300L, 650L + rtt / 3));
            }
            return offlineMode ? 950L : Math.max(1300L, Math.min(2100L, 1400L + rtt / 4));
        }
        if ("unclear".equals(status)) {
            return offlineMode ? 1400L : 1800L;
        }
        if (phonePanned) {
            return offlineMode ? 450L : 800L;
        }
        int step = Math.max(0, Math.min(5, consecutiveNotFound));
        return offlineMode ? (650L + step * 150L) : (1100L + step * 320L);
    }
}
