package app.aipages;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.Consumer;

/** Keep a single editable transcript across the recognizer's shorter utterances. */
final class KitchenDictation implements RecognitionListener {
    private final SpeechRecognizer recognizer;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AlertDialog dialog;
    private final StringBuilder transcript = new StringBuilder();
    private final Consumer<String> result;
    private String partial = "";
    private boolean closed, finishing, listening, switching;
    private final Activity activity;
    private final String primary = "ru".equals(Locale.getDefault().getLanguage()) ? "ru-RU" : "en-US";
    private String language = Build.VERSION.SDK_INT >= 34 ? "" : primary;
    KitchenDictation(Activity activity, Consumer<String> result) {
        this.result = result;
        this.activity = activity;
        recognizer = SpeechRecognizer.createSpeechRecognizer(activity);
        recognizer.setRecognitionListener(this);
        dialog = new AlertDialog.Builder(activity).setTitle("Kitchen update")
                .setMessage("Listening… Pause between items and tap Done when finished.")
                .setNeutralButton("Language",null)
                .setPositiveButton("Done",null)
                .setNegativeButton("Cancel",(d,w)->finish(false))
                .setOnCancelListener(d->finish(false)).create();
    }
    void start() {
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> chooseLanguage());
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            finishing = true;
            if (!listening) { finish(true); return; }
            recognizer.stopListening();
            handler.postDelayed(() -> finish(true), 1200);
        });
        listen();
    }
    private void chooseLanguage() {
        boolean auto = Build.VERSION.SDK_INT >= 34;
        String[] labels = auto ? new String[]{"Auto (Русский + English)", "Русский", "English"}
                : new String[]{"Русский", "English"};
        String[] tags = auto ? new String[]{"", "ru-RU", "en-US"} : new String[]{"ru-RU", "en-US"};
        new AlertDialog.Builder(activity).setTitle("Dictation language")
                .setSingleChoiceItems(labels, Arrays.asList(tags).indexOf(language), (picker, index) -> {
                    picker.dismiss();
                    language = tags[index];
                    if (listening) {
                        switching = true;
                        recognizer.stopListening();
                    } else listen();
                }).show();
    }

    static Intent recognitionIntent(String language, String primary) {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language.isEmpty() ? primary : language);
        if (language.isEmpty() && Build.VERSION.SDK_INT >= 34) {
            ArrayList<String> languages = new ArrayList<>(Arrays.asList("ru-RU", "en-US"));
            intent.putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_BALANCED)
                    .putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, languages)
                    .putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES, languages);
        }
        return intent;
    }

    private void listen() {
        if (closed || finishing || listening) return;
        listening = true;
        recognizer.startListening(recognitionIntent(language, primary));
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
        listening = false;
        switching = false;
        String words = words(b);
        if (!words.isEmpty()) partial = words;
        acceptPartial();
        dialog.setMessage(text());
        if (finishing) finish(true); else handler.postDelayed(this::listen, 150);
    }
    @Override public void onError(int code) {
        if (closed) return;
        listening = false;
        acceptPartial();
        if (finishing) { finish(true); return; }
        if (switching || code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            switching = false;
            handler.postDelayed(this::listen, 200);
        } else {
            dialog.setMessage(text()+"\nDictation stopped ("+code+"). Choose Language to retry or Done to keep your words.");
        }
    }
    @Override public void onReadyForSpeech(Bundle b) {}
    @Override public void onBeginningOfSpeech() {}
    @Override public void onRmsChanged(float value) {}
    @Override public void onBufferReceived(byte[] b) {}
    @Override public void onEndOfSpeech() {}
    @Override public void onEvent(int event, Bundle b) {}
}
