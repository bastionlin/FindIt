package org.neocedrus.findit;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;

import java.util.ArrayList;
import java.util.Locale;

final class SpeechControls {
    interface Listener {
        void heard(String words);
        void noResult(int error);
    }

    private final Context context;
    private final TextToSpeech tts;
    private SpeechRecognizer recognizer;
    private boolean ready;
    private boolean closed;
    private int utterance;

    SpeechControls(Context context, Runnable onStatusChanged) {
        this.context = context;
        tts = new TextToSpeech(context, status -> new Handler(Looper.getMainLooper())
                .post(() -> configureVoice(status, onStatusChanged)));
    }

    private void configureVoice(int status, Runnable onStatusChanged) {
        if (closed) return;
        ready = status == TextToSpeech.SUCCESS && tts.setLanguage(Locale.US) >= 0;
        onStatusChanged.run();
    }

    boolean available() {
        return SpeechRecognizer.isRecognitionAvailable(context);
    }

    boolean listening() {
        return recognizer != null;
    }

    boolean speaking() {
        return ready && tts.isSpeaking();
    }

    boolean canSpeak() {
        return ready;
    }

    void speak(String text) {
        if (ready && !listening()) {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "findit-" + (++utterance));
        }
    }

    void stopSpeech() {
        if (ready) tts.stop();
    }

    void listen(Listener listener) {
        cancelListening();
        stopSpeech();
        try {
            SpeechRecognizer current = SpeechRecognizer.createSpeechRecognizer(context);
            recognizer = current;
            current.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) {}
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float rmsdB) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() {}
                @Override public void onPartialResults(Bundle partialResults) {}
                @Override public void onEvent(int eventType, Bundle params) {}

                @Override
                public void onError(int error) {
                    if (recognizer != current) return;
                    cancelListening();
                    listener.noResult(error);
                }

                @Override
                public void onResults(Bundle results) {
                    if (recognizer != current) return;
                    ArrayList<String> words = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    cancelListening();
                    if (words == null || words.isEmpty()) listener.noResult(SpeechRecognizer.ERROR_NO_MATCH);
                    else listener.heard(words.get(0));
                }
            });
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            current.startListening(intent);
        } catch (RuntimeException error) {
            cancelListening();
            listener.noResult(SpeechRecognizer.ERROR_CLIENT);
        }
    }

    void cancelListening() {
        if (recognizer == null) return;
        SpeechRecognizer current = recognizer;
        recognizer = null;
        current.cancel();
        current.destroy();
    }

    void close() {
        closed = true;
        cancelListening();
        tts.shutdown();
    }
}
