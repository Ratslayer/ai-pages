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
    private SpeechRecognizer recognizer;
    private boolean usingAuto, detectionReported;
    private String autoStatus = "";
    private String autoPrimary;
    private final java.util.Set<String> requestedModels = new java.util.HashSet<>();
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
        autoPrimary = primary;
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
            intent.putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                    .putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_QUICK_RESPONSE)
                    .putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, languages)
                    .putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES, languages);
        }
        return intent;
    }

    private void listen() {
        if (closed || finishing || listening) return;
        boolean auto = language.isEmpty();
        if (recognizer == null || usingAuto != auto) {
            if (recognizer != null) recognizer.destroy();
            usingAuto = auto;
            autoStatus = "";
            recognizer = auto && Build.VERSION.SDK_INT >= 34
                    && SpeechRecognizer.isOnDeviceRecognitionAvailable(activity)
                    ? SpeechRecognizer.createOnDeviceSpeechRecognizer(activity)
                    : SpeechRecognizer.createSpeechRecognizer(activity);
            recognizer.setRecognitionListener(this);
            if (auto && Build.VERSION.SDK_INT >= 34) prepareModels(recognizer);
        }
        detectionReported = false;
        listening = true;
        recognizer.startListening(recognitionIntent(language, autoPrimary));
    }
    @android.annotation.TargetApi(34)
    private void prepareModels(SpeechRecognizer engine) {
        for (String tag : Arrays.asList("ru-RU", "en-US")) {
            Intent request = recognitionIntent(tag, tag);
            engine.checkRecognitionSupport(request, activity.getMainExecutor(), new android.speech.RecognitionSupportCallback() {
                @Override public void onSupportResult(android.speech.RecognitionSupport support) {
                    if (closed || engine != recognizer) return;
                    if (support.getSupportedOnDeviceLanguages().contains(tag)
                            && !support.getInstalledOnDeviceLanguages().contains(tag)
                            && !support.getPendingOnDeviceLanguages().contains(tag)
                            && requestedModels.add(tag)) {
                        engine.triggerModelDownload(request);
                    }
                }
                @Override public void onError(int error) {}
            });
        }
    }

    @Override public void onLanguageDetection(Bundle info) {
        if (closed || !language.isEmpty() || Build.VERSION.SDK_INT < 34) return;
        String detected = info.getString(SpeechRecognizer.DETECTED_LANGUAGE);
        if (detected == null) return;
        detectionReported = true;
        autoStatus = "";
        int status = info.getInt(SpeechRecognizer.LANGUAGE_SWITCH_RESULT);
        if (status == SpeechRecognizer.LANGUAGE_SWITCH_RESULT_SUCCEEDED) {
            autoPrimary = detected;
            autoStatus = "";
        } else if (status == SpeechRecognizer.LANGUAGE_SWITCH_RESULT_SKIPPED_NO_MODEL) {
            autoStatus = "Auto needs the " + detected + " speech model. Choose Language for manual dictation.";
        } else if (status == SpeechRecognizer.LANGUAGE_SWITCH_RESULT_FAILED) {
            autoStatus = "Android could not switch to " + detected + ". Choose Language for manual dictation.";
        }
        showTranscript();
    }
    private void showTranscript() {
        dialog.setMessage(usingAuto && !autoStatus.isEmpty() ? text() + "\n" + autoStatus : text());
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
        if (recognizer != null) recognizer.destroy();
        dialog.dismiss();
        result.accept(keep ? text() : null);
    }
    @Override public void onPartialResults(Bundle b) {
        if (!closed) { partial = words(b); showTranscript(); }
    }
    @Override public void onResults(Bundle b) {
        if (closed) return;
        listening = false;
        switching = false;
        String words = words(b);
        if (!words.isEmpty()) partial = words;
        acceptPartial();
        if (usingAuto && !detectionReported && autoStatus.isEmpty()) {
            autoStatus = "Android did not report a language. Choose Русский if the transcript is wrong.";
        }
        showTranscript();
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
