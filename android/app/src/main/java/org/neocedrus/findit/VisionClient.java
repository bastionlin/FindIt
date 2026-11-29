package org.neocedrus.findit;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class VisionClient {
    record Observation(String status, double x, double y, String context, float[] box, double confidence, String label) {
        Observation(String status, double x, double y, String context) {
            this(status, x, y, context, null, 0, "");
        }
    }

    record SweepItem(String label, double x, double y, float[] box, double confidence, String context, boolean enrolled) {}

    record SweepResult(String status, String room, List<SweepItem> items) {}

    record EnrollResult(String id, String name, float[] box, boolean hasVisualPrompt, long createdAt) {}

    record Settings(String url, String code) {
        static Settings parse(String address, String code) {
            URI uri;
            try {
                uri = URI.create(address.trim()).normalize();
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException("Enter a valid FindIt server URL.");
            }
            String host = uri.getHost();
            String scheme = uri.getScheme();
            if (host == null || scheme == null || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null
                    || uri.getPort() > 65535 || uri.getPort() == 0) {
                throw new IllegalArgumentException("Enter the base URL with http:// or https:// (for example http://192.168.1.25:8765).");
            }
            if (!"https".equalsIgnoreCase(scheme)
                    && !(BuildConfig.DEBUG && "http".equalsIgnoreCase(scheme) && privateHost(host))) {
                throw new IllegalArgumentException("Use HTTPS, or a local development address with the debug app.");
            }
            String token = code.trim();
            if (!token.matches("[!-~]{0,200}")) {
                throw new IllegalArgumentException("Enter the FindIt access code without spaces.");
            }
            return new Settings(uri.toASCIIString().replaceAll("/+$", ""), token);
        }

        private static boolean privateHost(String hostname) {
            String host = hostname.toLowerCase(Locale.ROOT);
            return host.equals("localhost") || host.equals("[::1]")
                    || host.matches("(?:127|10)\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}")
                    || host.matches("192\\.168\\.[0-9]{1,3}\\.[0-9]{1,3}")
                    || host.matches("172\\.(?:1[6-9]|2[0-9]|3[01])\\.[0-9]{1,3}\\.[0-9]{1,3}");
        }
    }

    static final class Failure extends IOException {
        final boolean stopSearch;
        final boolean authOrClientError;

        Failure(String message, boolean stopSearch) {
            this(message, stopSearch, stopSearch);
        }

        Failure(String message, boolean stopSearch, boolean authOrClientError) {
            super(message);
            this.stopSearch = stopSearch;
            this.authOrClientError = authOrClientError;
        }
    }

    static final class Call {
        private HttpURLConnection connection;
        private boolean cancelled;

        void cancel() {
            HttpURLConnection active;
            synchronized (this) {
                cancelled = true;
                active = connection;
            }
            if (active != null) active.disconnect();
        }

        Observation detect(Settings settings, String target, byte[] jpeg) throws IOException {
            return detect(settings, target, jpeg, null);
        }

        Observation detect(Settings settings, String target, byte[] jpeg, String enrolledId) throws IOException {
            try {
                String frame = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP);
                JSONObject body = new JSONObject().put("target", target).put("frame", frame);
                if (enrolledId != null && !enrolledId.isEmpty()) {
                    body.put("enrolled_id", enrolledId);
                }
                JSONObject json = exchange(settings, "POST", "/detect", body);
                String status = json.getString("status");
                if (status.equals("found")) {
                    double x = json.getDouble("x");
                    double y = json.getDouble("y");
                    if (!(x >= 0 && x <= 1 && y >= 0 && y <= 1)) throw new JSONException("Position");
                    float[] box = parseBox(json.optJSONArray("box"));
                    double confidence = json.isNull("confidence") ? 0 : json.optDouble("confidence", 0);
                    String label = json.isNull("label") ? "" : json.optString("label", "");
                    return new Observation(status, x, y, json.isNull("context") ? "" : json.getString("context"),
                            box, confidence, label);
                }
                if (status.equals("not_found") || status.equals("unclear")) {
                    return new Observation(status, 0, 0, "", null, 0, "");
                }
                throw new JSONException("Observation status");
            } catch (JSONException error) {
                throw new Failure("The server sent an unreadable result. Retrying.", false, false);
            }
        }

        SweepResult sweep(Settings settings, byte[] jpeg, String room) throws IOException {
            try {
                String frame = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP);
                JSONObject body = new JSONObject().put("frame", frame);
                if (room != null && !room.isEmpty()) body.put("room", room);
                JSONObject json = exchange(settings, "POST", "/sweep", body);
                String status = json.getString("status");
                String outRoom = json.isNull("room") ? "" : json.optString("room", "");
                List<SweepItem> items = new ArrayList<>();
                JSONArray array = json.optJSONArray("items");
                if (array != null) {
                    for (int i = 0; i < array.length(); i++) {
                        JSONObject item = array.getJSONObject(i);
                        float[] box = parseBox(item.optJSONArray("box"));
                        double x = item.getDouble("x");
                        double y = item.getDouble("y");
                        if (box == null) {
                            box = new float[]{
                                    (float) Math.max(0, x - 0.08), (float) Math.max(0, y - 0.08),
                                    (float) Math.min(1, x + 0.08), (float) Math.min(1, y + 0.08)
                            };
                        }
                        items.add(new SweepItem(
                                item.getString("label"),
                                x,
                                y,
                                box,
                                item.optDouble("confidence", 0),
                                item.isNull("context") ? "" : item.optString("context", ""),
                                item.optBoolean("enrolled", false)
                        ));
                    }
                }
                return new SweepResult(status, outRoom, items);
            } catch (JSONException error) {
                throw new Failure("The server sent an unreadable sweep result. Retrying.", false, false);
            }
        }

        EnrollResult enroll(Settings settings, String name, byte[] jpeg, float[] box) throws IOException {
            try {
                String frame = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP);
                JSONObject body = new JSONObject().put("name", name).put("frame", frame);
                if (box != null && box.length == 4) {
                    JSONArray arr = new JSONArray();
                    for (float v : box) arr.put(v);
                    body.put("box", arr);
                }
                JSONObject json = exchange(settings, "POST", "/enroll", body);
                return new EnrollResult(
                        json.getString("id"),
                        json.getString("name"),
                        parseBox(json.optJSONArray("box")),
                        json.optBoolean("has_visual_prompt", false),
                        json.optLong("created_at", System.currentTimeMillis())
                );
            } catch (JSONException error) {
                throw new Failure("The server sent an unreadable enroll response.", false, false);
            }
        }

        void deleteEnrolled(Settings settings, String itemId) throws IOException {
            try {
                exchange(settings, "DELETE", "/enrolled/" + itemId, null);
            } catch (JSONException error) {
                throw new Failure("Could not delete enrolled item on server.", false, false);
            }
        }

        void check(Settings settings) throws IOException {
            try {
                JSONObject result = exchange(settings, "GET", "/health", null);
                if (!"findit".equals(result.getString("service"))) throw new JSONException("Service");
                if (!result.getBoolean("ready")) {
                    throw new Failure("Connected, but the local vision model is not ready yet. Check the server terminal.", true, false);
                }
            } catch (JSONException error) {
                throw new Failure("This URL did not return a FindIt health response.", true, false);
            }
        }

        private static float[] parseBox(JSONArray arr) {
            if (arr == null || arr.length() != 4) return null;
            float x1 = (float) arr.optDouble(0, -1);
            float y1 = (float) arr.optDouble(1, -1);
            float x2 = (float) arr.optDouble(2, -1);
            float y2 = (float) arr.optDouble(3, -1);
            if (x1 >= 0f && y1 >= 0f && x2 <= 1f && y2 <= 1f && x2 > x1 && y2 > y1) {
                return new float[]{x1, y1, x2, y2};
            }
            return null;
        }

        private JSONObject exchange(Settings settings, String method, String path, JSONObject body)
                throws IOException, JSONException {
            HttpURLConnection request = (HttpURLConnection) URI.create(settings.url() + path)
                    .toURL().openConnection();
            synchronized (this) {
                if (cancelled) {
                    request.disconnect();
                    throw new IOException("Cancelled");
                }
                connection = request;
            }
            try {
                request.setConnectTimeout(2500);
                request.setReadTimeout(20000);
                request.setInstanceFollowRedirects(false);
                request.setRequestMethod(method);
                request.setRequestProperty("Accept", "application/json");
                if (!settings.code().isEmpty()) {
                    request.setRequestProperty("Authorization", "Bearer " + settings.code());
                }
                if (body != null) {
                    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                    request.setDoOutput(true);
                    request.setRequestProperty("Content-Type", "application/json");
                    request.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream output = request.getOutputStream()) {
                        output.write(bytes);
                    }
                }
                int status = request.getResponseCode();
                if (status == 200) return new JSONObject(read(request.getInputStream()));
                String message = "FindIt server returned HTTP " + status + ".";
                try {
                    String detail = new JSONObject(read(request.getErrorStream())).optString("detail");
                    if (!detail.isEmpty() && detail.length() <= 180) message = detail;
                } catch (JSONException ignored) {
                    // A proxy may return HTML instead of FindIt's JSON error.
                }
                boolean stop = status >= 300 && status < 500 && status != 408 && status != 429;
                boolean authOrClient = status == 400 || status == 401 || status == 403 || status == 413 || status == 415 || status == 422;
                throw new Failure(message, stop, authOrClient);
            } finally {
                request.disconnect();
                synchronized (this) {
                    connection = null;
                }
            }
        }

        private static String read(InputStream stream) throws IOException {
            if (stream == null) return "";
            try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[2048];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > 65536) throw new IOException("Response too large");
                    output.write(buffer, 0, count);
                }
                return new String(output.toByteArray(), StandardCharsets.UTF_8);
            }
        }
    }
}
