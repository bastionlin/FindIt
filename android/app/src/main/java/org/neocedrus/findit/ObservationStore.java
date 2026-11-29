package org.neocedrus.findit;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class ObservationStore extends SQLiteOpenHelper {
    private static final int DB_VERSION = 2;
    private static final String[] DEFAULT_PRESETS = {
            "Keys", "Wallet", "Glasses", "Phone", "Mug", "Remote", "Pill bottle", "Cane"
    };

    record Sighting(String target, String context, String room, long timestamp) {
        Sighting(String context, long timestamp) {
            this("", context, "", timestamp);
        }
    }

    record EnrolledItem(
            String id,
            String name,
            String normalizedName,
            float[] box,
            String imagePath,
            float[] signature,
            long createdAt,
            boolean synced
    ) {}

    ObservationStore(Context context) {
        super(context, "findit.db", null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE sightings (target TEXT PRIMARY KEY, "
                + "context TEXT NOT NULL, room TEXT NOT NULL DEFAULT '', seen_at INTEGER NOT NULL)");
        createExtraTables(database);
    }

    @Override
    public void onUpgrade(SQLiteDatabase database, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            database.execSQL("ALTER TABLE sightings ADD COLUMN room TEXT NOT NULL DEFAULT ''");
            createExtraTables(database);
        }
    }

    private static void createExtraTables(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE IF NOT EXISTS sighting_history ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "target TEXT NOT NULL, context TEXT NOT NULL, room TEXT NOT NULL DEFAULT '', seen_at INTEGER NOT NULL)");
        database.execSQL("CREATE TABLE IF NOT EXISTS presets ("
                + "target TEXT PRIMARY KEY, sort_order INTEGER NOT NULL)");
        database.execSQL("CREATE TABLE IF NOT EXISTS enrolled_items ("
                + "id TEXT PRIMARY KEY, name TEXT NOT NULL, normalized_name TEXT NOT NULL, "
                + "box TEXT NOT NULL, image_path TEXT NOT NULL, signature BLOB NOT NULL, "
                + "created_at INTEGER NOT NULL, synced INTEGER NOT NULL DEFAULT 0)");
    }

    void remember(String target, String context) {
        remember(target, context, "");
    }

    void remember(String target, String context, String room) {
        String k = key(target);
        if (k.isEmpty()) return;
        String cleanContext = context == null ? "" : context;
        String cleanRoom = room == null ? "" : room.trim();
        long now = System.currentTimeMillis();
        SQLiteDatabase db = getWritableDatabase();

        ContentValues row = new ContentValues();
        row.put("target", k);
        row.put("context", cleanContext);
        row.put("room", cleanRoom);
        row.put("seen_at", now);
        db.insertWithOnConflict("sightings", null, row, SQLiteDatabase.CONFLICT_REPLACE);

        ContentValues hist = new ContentValues();
        hist.put("target", k);
        hist.put("context", cleanContext);
        hist.put("room", cleanRoom);
        hist.put("seen_at", now);
        db.insert("sighting_history", null, hist);
        db.execSQL("DELETE FROM sighting_history WHERE id NOT IN "
                + "(SELECT id FROM sighting_history ORDER BY seen_at DESC, id DESC LIMIT 60)");
    }

    Sighting lastSeen(String target) {
        try (var rows = getReadableDatabase().query(
                "sightings",
                new String[]{"target", "context", "room", "seen_at"},
                "target = ?",
                new String[]{key(target)},
                null,
                null,
                null
        )) {
            if (!rows.moveToFirst()) return null;
            return new Sighting(rows.getString(0), rows.getString(1), rows.getString(2), rows.getLong(3));
        }
    }

    List<Sighting> recentSightings(int limit) {
        List<Sighting> out = new ArrayList<>();
        try (var rows = getReadableDatabase().query(
                "sightings",
                new String[]{"target", "context", "room", "seen_at"},
                null,
                null,
                null,
                null,
                "seen_at DESC",
                String.valueOf(Math.max(1, limit))
        )) {
            while (rows.moveToNext()) {
                out.add(new Sighting(rows.getString(0), rows.getString(1), rows.getString(2), rows.getLong(3)));
            }
        }
        return out;
    }

    void clear() {
        SQLiteDatabase db = getWritableDatabase();
        db.delete("sightings", null, null);
        db.delete("sighting_history", null, null);
    }

    List<String> presets(SharedPreferences prefs) {
        SQLiteDatabase db = getWritableDatabase();
        if (!prefs.getBoolean("presets_seeded", false)) {
            for (int i = 0; i < DEFAULT_PRESETS.length; i++) {
                ContentValues row = new ContentValues();
                row.put("target", DEFAULT_PRESETS[i]);
                row.put("sort_order", i);
                db.insertWithOnConflict("presets", null, row, SQLiteDatabase.CONFLICT_IGNORE);
            }
            prefs.edit().putBoolean("presets_seeded", true).apply();
        }
        List<String> out = new ArrayList<>();
        try (var rows = db.query("presets", new String[]{"target"}, null, null, null, null, "sort_order ASC, target ASC")) {
            while (rows.moveToNext()) {
                out.add(rows.getString(0));
            }
        }
        return out;
    }

    void addPreset(String target) {
        String clean = Guidance.cleanObject(target);
        if (clean.isEmpty()) return;
        String display = Character.toUpperCase(clean.charAt(0)) + clean.substring(1);
        SQLiteDatabase db = getWritableDatabase();
        // Remove case-insensitive duplicates first so user edits stay tidy.
        db.delete("presets", "LOWER(target) = ?", new String[]{clean.toLowerCase(Locale.ROOT)});
        ContentValues row = new ContentValues();
        row.put("target", display);
        row.put("sort_order", (int) (System.currentTimeMillis() / 1000L));
        db.insertWithOnConflict("presets", null, row, SQLiteDatabase.CONFLICT_REPLACE);
    }

    void removePreset(String target) {
        String clean = Guidance.cleanObject(target);
        if (clean.isEmpty()) return;
        getWritableDatabase().delete("presets", "LOWER(target) = ?", new String[]{clean.toLowerCase(Locale.ROOT)});
    }

    void restoreDefaultPresets(SharedPreferences prefs) {
        SQLiteDatabase db = getWritableDatabase();
        db.delete("presets", null, null);
        prefs.edit().putBoolean("presets_seeded", false).apply();
        presets(prefs);
    }

    void saveEnrolled(EnrolledItem item) {
        ContentValues row = new ContentValues();
        row.put("id", item.id());
        row.put("name", item.name());
        row.put("normalized_name", item.normalizedName());
        row.put("box", encodeBox(item.box()));
        row.put("image_path", item.imagePath());
        row.put("signature", encodeFloats(item.signature()));
        row.put("created_at", item.createdAt());
        row.put("synced", item.synced() ? 1 : 0);
        getWritableDatabase().insertWithOnConflict("enrolled_items", null, row, SQLiteDatabase.CONFLICT_REPLACE);
    }

    void markEnrolledSynced(String id, float[] serverBox) {
        ContentValues row = new ContentValues();
        row.put("synced", 1);
        if (serverBox != null && serverBox.length == 4) {
            row.put("box", encodeBox(serverBox));
        }
        getWritableDatabase().update("enrolled_items", row, "id = ?", new String[]{id});
    }

    List<EnrolledItem> enrolledItems() {
        List<EnrolledItem> out = new ArrayList<>();
        try (var rows = getReadableDatabase().query(
                "enrolled_items",
                new String[]{"id", "name", "normalized_name", "box", "image_path", "signature", "created_at", "synced"},
                null, null, null, null, "created_at DESC"
        )) {
            while (rows.moveToNext()) {
                out.add(new EnrolledItem(
                        rows.getString(0),
                        rows.getString(1),
                        rows.getString(2),
                        decodeBox(rows.getString(3)),
                        rows.getString(4),
                        decodeFloats(rows.getBlob(5)),
                        rows.getLong(6),
                        rows.getInt(7) != 0
                ));
            }
        }
        return out;
    }

    EnrolledItem findEnrolled(String target) {
        String norm = key(target);
        if (norm.isEmpty()) return null;
        List<EnrolledItem> items = enrolledItems();
        for (EnrolledItem item : items) {
            if (item.id().equalsIgnoreCase(norm) || item.normalizedName().equals(norm)) {
                return item;
            }
        }
        OfflineVisionLogic.TargetSpec spec = OfflineVisionLogic.parseTarget(norm);
        if (spec.prompt() != null) {
            for (EnrolledItem item : items) {
                OfflineVisionLogic.TargetSpec itemSpec = OfflineVisionLogic.parseTarget(item.name());
                if (item.normalizedName().equals(spec.prompt())
                        || (itemSpec.prompt() != null && itemSpec.prompt().equals(spec.prompt()))) {
                    return item;
                }
            }
        }
        return null;
    }

    void deleteEnrolled(String id) {
        String path = null;
        try (var rows = getReadableDatabase().query(
                "enrolled_items", new String[]{"image_path"}, "id = ?", new String[]{id}, null, null, null)) {
            if (rows.moveToFirst()) path = rows.getString(0);
        }
        getWritableDatabase().delete("enrolled_items", "id = ?", new String[]{id});
        if (path != null && !path.isEmpty()) {
            File file = new File(path);
            if (file.exists()) file.delete();
        }
    }

    static String key(String target) {
        return Guidance.cleanObject(target).toLowerCase(Locale.ROOT);
    }

    static String slugId(String name) {
        String norm = key(name);
        String slug = norm.replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (slug.length() > 64) slug = slug.substring(0, 64);
        return slug.isEmpty() ? "item" : slug;
    }

    private static String encodeBox(float[] box) {
        if (box == null || box.length != 4) return "0.18,0.18,0.82,0.82";
        return String.format(Locale.US, "%.4f,%.4f,%.4f,%.4f", box[0], box[1], box[2], box[3]);
    }

    private static float[] decodeBox(String raw) {
        if (raw == null) return new float[]{0.18f, 0.18f, 0.82f, 0.82f};
        String[] parts = raw.split(",");
        if (parts.length != 4) return new float[]{0.18f, 0.18f, 0.82f, 0.82f};
        try {
            return new float[]{
                    Float.parseFloat(parts[0]),
                    Float.parseFloat(parts[1]),
                    Float.parseFloat(parts[2]),
                    Float.parseFloat(parts[3])
            };
        } catch (NumberFormatException ignored) {
            return new float[]{0.18f, 0.18f, 0.82f, 0.82f};
        }
    }

    private static byte[] encodeFloats(float[] values) {
        if (values == null || values.length == 0) return new byte[0];
        ByteBuffer buf = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : values) buf.putFloat(v);
        return buf.array();
    }

    private static float[] decodeFloats(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length % 4 != 0) return new float[0];
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        float[] out = new float[bytes.length / 4];
        for (int i = 0; i < out.length; i++) out[i] = buf.getFloat();
        return out;
    }
}
