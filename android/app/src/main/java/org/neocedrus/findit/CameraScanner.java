package org.neocedrus.findit;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.view.Surface;

import androidx.activity.ComponentActivity;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.ZoomState;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

final class CameraScanner {
    interface Callback {
        void ready();
        void failed();
    }

    record CapturedFrame(byte[] jpeg, int width, int height) {}

    interface FrameCallback {
        void complete(CapturedFrame frame);
    }

    private static final long FRAME_TIMEOUT_MS = 2500;

    private final ComponentActivity activity;
    private final PreviewView view;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor worker;
    private final AtomicReference<FrameCallback> pendingFrame = new AtomicReference<>();
    private ProcessCameraProvider provider;
    private Camera camera;
    private ImageAnalysis analysis;
    private Runnable frameTimeout;
    private int generation;
    private volatile boolean active;
    private volatile float minZoom = 1f;
    private volatile float maxZoom = 1f;
    private volatile float currentZoom = 1f;

    CameraScanner(ComponentActivity activity, PreviewView view, Executor worker) {
        this.activity = activity;
        this.view = view;
        this.worker = worker;
    }

    void start(Callback callback) {
        stop();
        int id = generation;
        var future = ProcessCameraProvider.getInstance(activity);
        future.addListener(() -> {
            if (generation != id) return;
            try {
                provider = future.get();
                var aspect = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY;
                var preview = new Preview.Builder()
                        .setResolutionSelector(new ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
                        .build();
                analysis = new ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .setTargetRotation(rotation())
                        .setResolutionSelector(new ResolutionSelector.Builder()
                                .setAspectRatioStrategy(aspect)
                                .setResolutionStrategy(new ResolutionStrategy(new Size(1280, 960),
                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                                .build())
                        .build();
                analysis.setAnalyzer(worker, image -> {
                    FrameCallback target = pendingFrame.getAndSet(null);
                    if (target == null) {
                        image.close();
                        return;
                    }
                    CapturedFrame frame = null;
                    try (image) {
                        frame = uprightJpeg(image);
                    } catch (RuntimeException ignored) {
                        // The next scheduled sample can recover from a bad buffer.
                    }
                    CapturedFrame result = frame;
                    main.post(() -> {
                        clearTimeout();
                        target.complete(result);
                    });
                });
                preview.setSurfaceProvider(view.getSurfaceProvider());
                camera = provider.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis);
                ZoomState initialZoom = camera.getCameraInfo().getZoomState().getValue();
                if (initialZoom != null) {
                    minZoom = initialZoom.getMinZoomRatio();
                    maxZoom = initialZoom.getMaxZoomRatio();
                    currentZoom = initialZoom.getZoomRatio();
                } else {
                    minZoom = 1f;
                    maxZoom = 1f;
                    currentZoom = 1f;
                }
                camera.getCameraInfo().getZoomState().observe(activity, state -> {
                    if (state != null && generation == id) {
                        minZoom = state.getMinZoomRatio();
                        maxZoom = state.getMaxZoomRatio();
                        currentZoom = state.getZoomRatio();
                    }
                });
                active = true;
                callback.ready();
            } catch (Exception error) {
                stop();
                callback.failed();
            }
        }, ContextCompat.getMainExecutor(activity));
    }

    int rotation() {
        return view.getDisplay() == null ? Surface.ROTATION_0 : view.getDisplay().getRotation();
    }

    boolean hasZoom() {
        return maxZoom > 1.05f;
    }

    float zoomRatio() {
        return currentZoom;
    }

    float maxZoomRatio() {
        return maxZoom;
    }

    float setZoomRatio(float ratio) {
        float clamped = Math.max(minZoom, Math.min(maxZoom, ratio));
        currentZoom = clamped;
        if (active && camera != null) {
            camera.getCameraControl().setZoomRatio(clamped);
        }
        return clamped;
    }

    void frame(FrameCallback callback) {
        if (!active || analysis == null) {
            callback.complete(null);
            return;
        }
        analysis.setTargetRotation(rotation());
        clearTimeout();
        FrameCallback previous = pendingFrame.getAndSet(callback);
        if (previous != null) previous.complete(null);
        frameTimeout = () -> {
            if (pendingFrame.compareAndSet(callback, null)) {
                callback.complete(null);
            }
        };
        main.postDelayed(frameTimeout, FRAME_TIMEOUT_MS);
    }

    private void clearTimeout() {
        if (frameTimeout != null) {
            main.removeCallbacks(frameTimeout);
            frameTimeout = null;
        }
    }

    private static CapturedFrame uprightJpeg(ImageProxy image) {
        int width = image.getWidth();
        int height = image.getHeight();
        var plane = image.getPlanes()[0];
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        ByteBuffer buffer = plane.getBuffer();
        buffer.rewind();

        Bitmap original;
        if (pixelStride == 4 && rowStride == width * 4) {
            original = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            original.copyPixelsFromBuffer(buffer);
        } else {
            byte[] tight = new byte[width * height * 4];
            byte[] row = new byte[rowStride];
            for (int y = 0; y < height; y++) {
                int remaining = Math.min(rowStride, buffer.remaining());
                buffer.get(row, 0, remaining);
                System.arraycopy(row, 0, tight, y * width * 4, Math.min(width * 4, remaining));
            }
            original = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            original.copyPixelsFromBuffer(ByteBuffer.wrap(tight));
        }

        Bitmap resized = original;
        Bitmap upright = original;
        try {
            float scale = Math.min(1f, 1024f / Math.max(original.getWidth(), original.getHeight()));
            if (scale < 1) {
                resized = Bitmap.createScaledBitmap(original, Math.round(original.getWidth() * scale),
                        Math.round(original.getHeight() * scale), true);
            }
            upright = resized;
            int rotationDegrees = image.getImageInfo().getRotationDegrees();
            if (rotationDegrees != 0) {
                Matrix matrix = new Matrix();
                matrix.postRotate(rotationDegrees);
                upright = Bitmap.createBitmap(resized, 0, 0, resized.getWidth(), resized.getHeight(), matrix, true);
            }
            var bytes = new ByteArrayOutputStream();
            if (!upright.compress(Bitmap.CompressFormat.JPEG, 84, bytes)) return null;
            return new CapturedFrame(bytes.toByteArray(), upright.getWidth(), upright.getHeight());
        } finally {
            if (upright != resized && upright != original) upright.recycle();
            if (resized != original) resized.recycle();
            original.recycle();
        }
    }

    void stop() {
        generation++;
        active = false;
        clearTimeout();
        pendingFrame.set(null);
        if (camera != null) {
            try {
                camera.getCameraControl().setZoomRatio(minZoom);
            } catch (RuntimeException ignored) {
                // Camera may already be unbound.
            }
        }
        camera = null;
        currentZoom = 1f;
        minZoom = 1f;
        maxZoom = 1f;
        if (analysis != null) analysis.clearAnalyzer();
        analysis = null;
        if (provider != null) provider.unbindAll();
    }
}
