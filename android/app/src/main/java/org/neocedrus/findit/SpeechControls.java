package org.neocedrus.findit;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.List;
import java.util.Locale;

final class SpeechControls {
    interface Listener {
        void phaseChanged(String phase);
        void heard(List<String> alternatives);
        void noResult(int error);
    }

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable onStatusChanged;
    private final TextToSpeech tts;
    private SpeechRecognizer recognizer;
    private boolean ready;
    private boolean closed;
    private int utterance;
    private String pendingSpeech;
    private float speechRate = 1f;

    SpeechControls(Context context, Runnable onStatusChanged) {
        this.context = context;
        this.onStatusChanged = onStatusChanged;
        tts = new TextToSpeech(context, status -> main.post(() -> configureVoice(status)));
    }

    private void configureVoice(int status) {
        if (closed) return;
        Locale preferred = Locale.getDefault();
        ready = status == TextToSpeech.SUCCESS
                && (("en".equals(preferred.getLanguage()) && tts.setLanguage(preferred) >= 0)
                || tts.setLanguage(Locale.US) >= 0);
        if (ready) {
            tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            tts.setSpeechRate(speechRate);
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) {}
                @Override public void onDone(String id) { finishUtterance(id, false); }
                @Override public void onStop(String id, boolean interrupted) { finishUtterance(id, false); }
                @Override public void onError(String id) { finishUtterance(id, true); }
                @Override public void onError(String id, int code) { finishUtterance(id, true); }
            });
        }
        onStatusChanged.run();
    }

    private void finishUtterance(String id, boolean failed) {
        main.post(() -> {
            if (!id.equals(pendingSpeech)) return;
            pendingSpeech = null;
            if (failed) {
                ready = false;
                onStatusChanged.run();
            }
        });
    }

    void setSpeechRate(float rate) {
        speechRate = rate;
        if (ready) tts.setSpeechRate(rate);
    }

    boolean available() {
        return onDeviceAvailable() || SpeechRecognizer.isRecognitionAvailable(context);
    }

    private boolean onDeviceAvailable() {
        return Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context);
    }

    boolean listening() {
        return recognizer != null;
    }

    boolean speaking() {
        return ready && (pendingSpeech != null || tts.isSpeaking());
    }

    boolean canSpeak() {
        return ready;
    }

    boolean speak(String text) {
        if (ready && !listening()) {
            pendingSpeech = "findit-" + (++utterance);
            if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, pendingSpeech) == TextToSpeech.SUCCESS) {
                return true;
            }
            pendingSpeech = null;
            ready = false;
            onStatusChanged.run();
        }
        return false;
    }

    void stopSpeech() {
        pendingSpeech = null;
        if (!closed) tts.stop();
    }

    void listen(Listener listener) {
        cancelListening();
        stopSpeech();
        startListening(listener, onDeviceAvailable());
    }

    private void startListening(Listener listener, boolean onDevice) {
        try {
            SpeechRecognizer current = onDevice && Build.VERSION.SDK_INT >= 31
                    ? SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    : SpeechRecognizer.createSpeechRecognizer(context);
            recognizer = current;
            current.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) {
                    if (recognizer == current) listener.phaseChanged("Listening…");
                }
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float rmsdB) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() {
                    if (recognizer == current) listener.phaseChanged("Processing command…");
                }
                @Override public void onPartialResults(Bundle partialResults) {}
                @Override public void onEvent(int eventType, Bundle params) {}

                @Override
                public void onError(int error) {
                    if (recognizer != current) return;
                    releaseRecognizer(false);
                    if (onDevice && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
                            || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                            || error == SpeechRecognizer.ERROR_CLIENT)
                            && SpeechRecognizer.isRecognitionAvailable(context)) {
                        listener.phaseChanged("Starting microphone…");
                        startListening(listener, false);
                    } else {
                        listener.noResult(error);
                    }
                }

                @Override
                public void onResults(Bundle results) {
                    if (recognizer != current) return;
                    List<String> words = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    releaseRecognizer(false);
                    if (words == null || words.isEmpty()) listener.noResult(SpeechRecognizer.ERROR_NO_MATCH);
                    else listener.heard(words);
                }
            });
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            current.startListening(intent);
        } catch (RuntimeException error) {
            cancelListening();
            if (onDevice && SpeechRecognizer.isRecognitionAvailable(context)) {
                startListening(listener, false);
            } else {
                listener.noResult(SpeechRecognizer.ERROR_CLIENT);
            }
        }
    }

    void cancelListening() {
        releaseRecognizer(true);
    }

    private void releaseRecognizer(boolean cancel) {
        if (recognizer == null) return;
        SpeechRecognizer current = recognizer;
        recognizer = null;
        if (cancel) current.cancel();
        current.destroy();
    }

    void close() {
        closed = true;
        cancelListening();
        tts.shutdown();
    }
}
