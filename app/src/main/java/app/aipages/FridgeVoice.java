package app.aipages;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.AssetManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Finished PCM files form the durable queue. Only the capture thread owns its AudioRecord. */
final class FridgeVoice {
    private static final int RATE = 16000, MAX_BYTES = 2 * RATE * 120;
    private static final String CLIP = "[0-9]{13}_[0-9a-f-]{36}_(auto|ru|en)";
    private final File directory;
    private final AssetManager assets;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable changed;
    private volatile boolean stopping;
    private boolean recording;
    private long clock;
    private String error = "";

    FridgeVoice(Context context, Runnable changed) throws IOException {
        this.context = context.getApplicationContext();
        directory = new File(context.getFilesDir(), "fridge-voice-" + SharedFridge.projectId(context));
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot save recordings.");
        assets = context.getAssets();
        this.changed = changed;
        String[] clips = clips();
        if (clips.length > 0) clock = Long.parseLong(clips[clips.length - 1].substring(0, 13));
    }

    private String[] clips() throws IOException {
        String[] names = directory.list((dir, name) -> name.matches(CLIP));
        if (names == null) throw new IOException("Cannot open saved recordings.");
        Arrays.sort(names);
        return names;
    }

    JSONObject state() throws JSONException, IOException {
        return new JSONObject().put("clips", new JSONArray(Arrays.asList(clips())))
                .put("recording", recording).put("stopping", stopping && recording).put("error", error);
    }

    @SuppressLint("MissingPermission") // The activity requests RECORD_AUDIO before calling start.
    void start(String language, String cloudOwner) throws IOException {
        if (recording) throw new IOException("A recording is already in progress.");
        if (!language.matches("auto|ru|en")) throw new IOException("Unknown recording language.");
        File cloudJob = cloudOwner == null ? null : FridgeUpload.newJob(context, cloudOwner, language);
        int buffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (buffer <= 0) throw new IOException("This microphone is unavailable.");
        AudioRecord mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(buffer, 8192));
        try {
            mic.startRecording();
            if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException();
        } catch (RuntimeException e) {
            mic.release();
            throw new IOException("Could not start the microphone.", e);
        }
        clock = Math.max(clock + 1, System.currentTimeMillis());
        File clip = cloudJob != null ? cloudJob : new File(directory, clock + "_" + UUID.randomUUID() + "_" + language);
        recording = true;
        stopping = false;
        error = "";
        new Thread(() -> capture(mic, clip, cloudOwner), "fridge-microphone").start();
    }

    void stop() { if (recording) stopping = true; }

    private void capture(AudioRecord mic, File clip, String cloudOwner) {
        File partial = new File(clip.getPath() + ".part");
        String failure = "";
        try {
            int length = 0;
            byte[] data = new byte[2048];
            try (FileOutputStream stream = new FileOutputStream(partial)) {
                while (!stopping && length < MAX_BYTES) {
                    int count = mic.read(data, 0, Math.min(data.length, MAX_BYTES - length));
                    if (count <= 0) throw new IOException("Microphone was interrupted.");
                    stream.write(data, 0, count);
                    length += count;
                }
                stream.getFD().sync();
            }
            if (length < RATE / 2) throw new IOException("Recording was too short. Tap the mic to try again.");
            if (!partial.renameTo(clip)) throw new IOException("Could not save the recording.");
            if (cloudOwner != null) FridgeUpload.schedule(context,cloudOwner);
        } catch (Exception e) {
            failure = e instanceof IOException ? e.getMessage() : "Recording failed.";
        } finally {
            mic.release();
            if (partial.exists()) partial.delete();
        }
        String finalError = failure;
        main.post(() -> {
            recording = false;
            error = finalError;
            changed.run();
        });
    }

    private File clip(String name) throws IOException {
        if (!name.matches(CLIP)) throw new IOException("Invalid voice clip.");
        return new File(directory, name);
    }

    String transcribe(String name) throws IOException {
        return transcribe(assets,clip(name),name.substring(name.lastIndexOf('_')+1));
    }

    static String transcribe(AssetManager assets, File file, String language) throws IOException {
        try {
            System.loadLibrary("fridge_voice");
            byte[] utf8 = decode(assets, file.getPath(), language);
            return new String(utf8, StandardCharsets.UTF_8).trim();
        } catch (LinkageError e) {
            throw new IOException("The voice engine could not load on this device.", e);
        }
    }

    void acknowledge(String name) throws IOException { Files.deleteIfExists(clip(name).toPath()); }

    private static native byte[] decode(AssetManager assets, String path, String language) throws IOException;
}
