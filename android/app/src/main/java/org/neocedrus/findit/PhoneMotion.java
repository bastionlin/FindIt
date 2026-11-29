package org.neocedrus.findit;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;

final class PhoneMotion implements SensorEventListener {
    private final SensorManager manager;
    private final Sensor gyro;
    private final Sensor rotation;
    private long lastFastMotion;
    private float[] orientation;

    PhoneMotion(Context context) {
        manager = context.getSystemService(SensorManager.class);
        gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        rotation = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
    }

    void start() {
        lastFastMotion = 0;
        orientation = null;
        if (gyro != null) manager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
        if (rotation != null) manager.registerListener(this, rotation, SensorManager.SENSOR_DELAY_GAME);
    }

    void stop() {
        manager.unregisterListener(this);
    }

    boolean steady() {
        return SystemClock.elapsedRealtime() - lastFastMotion > 350;
    }

    float[] position() {
        return orientation;
    }

    boolean isCurrent(float[] captured) {
        return withinDegrees(captured, 25.0);
    }

    boolean pannedSince(float[] previous, double degrees) {
        if (previous == null || orientation == null) return false;
        return !withinDegrees(previous, degrees);
    }

    private boolean withinDegrees(float[] captured, double degrees) {
        if (captured == null || orientation == null) return true;
        double dot = 0;
        for (int i = 0; i < 4; i++) dot += captured[i] * orientation[i];
        return Math.abs(dot) >= Math.cos(Math.toRadians(degrees / 2.0));
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
            float[] v = event.values;
            if (v[0] * v[0] + v[1] * v[1] + v[2] * v[2] > .75 * .75) {
                lastFastMotion = SystemClock.elapsedRealtime();
            }
        } else if (event.sensor.getType() == Sensor.TYPE_GAME_ROTATION_VECTOR) {
            float[] quaternion = new float[4];
            SensorManager.getQuaternionFromVector(quaternion, event.values);
            orientation = quaternion;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}
}
