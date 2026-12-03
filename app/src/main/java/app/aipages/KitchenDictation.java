package app.aipages;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import java.util.ArrayList;
import java.util.function.Consumer;

/** Keep a single editable transcript across the recognizer's shorter utterances. */
final class KitchenDictation implements RecognitionListener {
    private final SpeechRecognizer recognizer;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AlertDialog dialog;
    private final StringBuilder transcript = new StringBuilder();
    private final Consumer<String> result;
    private String partial = "";
    private boolean closed, finishing;
    KitchenDictation(Activity activity, Consumer<String> result) {
        this.result = result;
        recognizer = SpeechRecognizer.createSpeechRecognizer(activity);
        recognizer.setRecognitionListener(this);
        dialog = new AlertDialog.Builder(activity).setTitle("Kitchen update")
                .setMessage("Listening… Pause between items and tap Done when finished.")
                .setPositiveButton("Done",null)
                .setNegativeButton("Cancel",(d,w)->finish(false))
                .setOnCancelListener(d->finish(false)).create();
    }
    void start() {
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            finishing = true;
            recognizer.stopListening();
            handler.postDelayed(() -> finish(true), 1200);
        });
        listen();
    }
    private void listen() {
        if (closed || finishing) return;
        recognizer.startListening(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS,true));
    }
    private String words(Bundle bundle) {
        ArrayList<String> lines = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return lines == null || lines.isEmpty() ? "" : lines.get(0);
    }
    private String text() { return (transcript.toString()+partial).trim(); }
    private void acceptPartial() {
        if (!partial.trim().isEmpty()) transcript.append(partial).append('\n');
        partial = "";
    }
    void finish(boolean keep) {
        if (closed) return;
        closed = true;
        handler.removeCallbacksAndMessages(null);
        recognizer.destroy();
        dialog.dismiss();
        result.accept(keep ? text() : null);
    }
    @Override public void onPartialResults(Bundle b) {
        if (!closed) { partial = words(b); dialog.setMessage(text()); }
    }
    @Override public void onResults(Bundle b) {
        if (closed) return;
        String words = words(b);
        if (!words.isEmpty()) partial = words;
        acceptPartial();
        dialog.setMessage(text());
        if (finishing) finish(true); else handler.postDelayed(this::listen, 150);
    }
    @Override public void onError(int code) {
        if (closed) return;
        acceptPartial();
        if (finishing) { finish(true); return; }
        if (code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            handler.postDelayed(this::listen, 200);
        } else {
            dialog.setMessage(text()+"\nDictation stopped ("+code+"). Tap Done to keep your words.");
        }
    }
    @Override public void onReadyForSpeech(Bundle b) {}
    @Override public void onBeginningOfSpeech() {}
    @Override public void onRmsChanged(float value) {}
    @Override public void onBufferReceived(byte[] b) {}
    @Override public void onEndOfSpeech() {}
    @Override public void onEvent(int event, Bundle b) {}
}
