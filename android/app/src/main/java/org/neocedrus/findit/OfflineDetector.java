package org.neocedrus.findit;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

final class OfflineDetector {
    private static final String MODEL_ASSET = "findit_offline.onnx";
    private static final String LABELS_ASSET = "findit_offline_labels.txt";

    private record DecodedImage(int[] argb, int width, int height) {}

    private final Context context;
    private final List<String> labels = new ArrayList<>();
    private final Set<String> belongingLabels = new HashSet<>();
    private final float[] inputBuffer = new float[3 * OfflineVisionLogic.MODEL_INPUT_SIZE * OfflineVisionLogic.MODEL_INPUT_SIZE];
    private OrtEnvironment env;
    private OrtSession session;
    private String inputName;
    private boolean closed;

    OfflineDetector(Context context) {
        this.context = context.getApplicationContext();
        loadLabels();
    }

    private void loadLabels() {
        try (InputStream in = context.getAssets().open(LABELS_ASSET);
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                String[] parts = trimmed.split("\t", 2);
                String label = parts[0].trim();
                labels.add(label);
                if (parts.length < 2 || "belonging".equals(parts[1].trim())) {
                    belongingLabels.add(label);
                }
            }
        } catch (IOException ignored) {
            // Labels missing only if asset packaging was stripped.
        }
    }

    synchronized boolean isReady() {
        return !closed && !labels.isEmpty();
    }

    boolean supportsTarget(String target, boolean hasEnrolled) {
        if (hasEnrolled) return true;
        return !OfflineVisionLogic.matchLabels(target, labels).isEmpty();
    }

    synchronized VisionClient.Observation detect(
            byte[] jpeg,
            String target,
            float[] enrolledSignature,
            String enrolledName
    ) throws IOException {
        if (closed) throw new IOException("Offline detector closed");
        DecodedImage decoded = decodeScaled(jpeg, 768);
        if (decoded == null || OfflineVisionLogic.isFrameUnclear(decoded.argb(), decoded.width(), decoded.height())) {
            return new VisionClient.Observation("unclear", 0, 0, "", null, 0, "");
        }
        if (!supportsTarget(target, enrolledSignature != null)) {
            return new VisionClient.Observation("not_found", 0, 0, "", null, 0, "");
        }
        List<OfflineVisionLogic.Detection> detections = runInference(decoded, OfflineVisionLogic.MIN_CONFIDENCE);
        return OfflineVisionLogic.selectTargetObservation(
                detections,
                decoded.argb(),
                decoded.width(),
                decoded.height(),
                target,
                labels,
                enrolledSignature,
                enrolledName
        );
    }

    synchronized VisionClient.SweepResult sweep(
            byte[] jpeg,
            String room,
            Map<String, float[]> enrolledSignatures
    ) throws IOException {
        if (closed) throw new IOException("Offline detector closed");
        DecodedImage decoded = decodeScaled(jpeg, 768);
        if (decoded == null || OfflineVisionLogic.isFrameUnclear(decoded.argb(), decoded.width(), decoded.height())) {
            return new VisionClient.SweepResult("unclear", room == null ? "" : room, List.of());
        }
        List<OfflineVisionLogic.Detection> detections = runInference(decoded, OfflineVisionLogic.MIN_SWEEP_CONFIDENCE);
        return OfflineVisionLogic.buildSweepResult(
                detections,
                room,
                belongingLabels,
                enrolledSignatures,
                decoded.argb(),
                decoded.width(),
                decoded.height()
        );
    }

    synchronized float[] autoEnrollBox(byte[] jpeg, String name) {
        DecodedImage decoded = decodeScaled(jpeg, 768);
        if (decoded == null || OfflineVisionLogic.isFrameUnclear(decoded.argb(), decoded.width(), decoded.height())) {
            return new float[]{0.18f, 0.18f, 0.82f, 0.82f};
        }
        try {
            List<OfflineVisionLogic.Detection> detections = runInference(decoded, OfflineVisionLogic.MIN_CONFIDENCE);
            return OfflineVisionLogic.pickEnrollBox(detections, name, labels);
        } catch (IOException error) {
            return new float[]{0.18f, 0.18f, 0.82f, 0.82f};
        }
    }

    float[] extractSignature(byte[] jpeg, float[] normBox) {
        DecodedImage decoded = decodeScaled(jpeg, 512);
        if (decoded == null) return new float[0];
        return OfflineVisionLogic.computeVisualSignature(decoded.argb(), decoded.width(), decoded.height(), normBox);
    }

    private List<OfflineVisionLogic.Detection> runInference(DecodedImage decoded, float minConf) throws IOException {
        ensureSession();
        OfflineVisionLogic.LetterboxTransform tx = OfflineVisionLogic.preprocessLetterbox(
                decoded.argb(),
                decoded.width(),
                decoded.height(),
                OfflineVisionLogic.MODEL_INPUT_SIZE,
                inputBuffer
        );
        long[] shape = {1, 3, OfflineVisionLogic.MODEL_INPUT_SIZE, OfflineVisionLogic.MODEL_INPUT_SIZE};
        try (OnnxTensor input = OnnxTensor.createTensor(env, FloatBuffer.wrap(inputBuffer), shape);
             OrtSession.Result results = session.run(Collections.singletonMap(inputName, input))) {
            Object raw = results.get(0).getValue();
            if (!(raw instanceof float[][][] batch) || batch.length == 0) {
                return List.of();
            }
            return OfflineVisionLogic.decodeAndNms(
                    batch[0],
                    labels,
                    tx,
                    minConf,
                    OfflineVisionLogic.NMS_IOU
            );
        } catch (OrtException error) {
            throw new IOException("On-device model failed: " + error.getMessage(), error);
        }
    }

    private void ensureSession() throws IOException {
        if (session != null) return;
        File modelFile = ensureModelFile();
        try {
            env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            opts.setIntraOpNumThreads(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors())));
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
            session = env.createSession(modelFile.getAbsolutePath(), opts);
            inputName = session.getInputNames().iterator().next();
        } catch (OrtException error) {
            throw new IOException("Could not load offline model: " + error.getMessage(), error);
        }
    }

    private File ensureModelFile() throws IOException {
        File dir = new File(context.getFilesDir(), "models");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Could not prepare offline model directory.");
        }
        File target = new File(dir, MODEL_ASSET);
        AssetManager assets = context.getAssets();
        long expectedLength = -1;
        try (var fd = assets.openFd(MODEL_ASSET)) {
            expectedLength = fd.getLength();
        } catch (IOException ignored) {
            // Compressed assets do not have an uncompressed fd length.
        }
        if (target.isFile() && target.length() > 1_000_000L
                && (expectedLength <= 0 || target.length() == expectedLength)) {
            return target;
        }
        File temp = new File(dir, MODEL_ASSET + ".tmp");
        try (InputStream in = assets.open(MODEL_ASSET);
             FileOutputStream out = new FileOutputStream(temp)) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.flush();
        }
        if (target.exists()) target.delete();
        if (!temp.renameTo(target)) {
            throw new IOException("Could not cache offline model.");
        }
        return target;
    }

    private static DecodedImage decodeScaled(byte[] jpeg, int maxSide) {
        if (jpeg == null || jpeg.length == 0) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        int sample = 1;
        int longest = Math.max(bounds.outWidth, bounds.outHeight);
        while (longest / (sample * 2) >= maxSide) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opts);
        if (decoded == null) return null;

        Bitmap scaled = decoded;
        try {
            int w = decoded.getWidth();
            int h = decoded.getHeight();
            float ratio = Math.min(1f, (float) maxSide / Math.max(w, h));
            if (ratio < 1f) {
                scaled = Bitmap.createScaledBitmap(decoded, Math.max(8, Math.round(w * ratio)),
                        Math.max(8, Math.round(h * ratio)), true);
            }
            int sw = scaled.getWidth();
            int sh = scaled.getHeight();
            int[] pixels = new int[sw * sh];
            scaled.getPixels(pixels, 0, sw, 0, 0, sw, sh);
            return new DecodedImage(pixels, sw, sh);
        } finally {
            if (scaled != decoded) scaled.recycle();
            decoded.recycle();
        }
    }

    synchronized void close() {
        closed = true;
        if (session != null) {
            try {
                session.close();
            } catch (OrtException ignored) {
                // Closing during teardown.
            }
            session = null;
        }
    }
}
