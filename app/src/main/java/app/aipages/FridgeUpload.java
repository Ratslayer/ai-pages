package app.aipages;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.work.*;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.FirebaseFirestoreException;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** The private per-user outbox survives closing the page or restarting Android. */
public final class FridgeUpload extends Worker {
    private static final String ENDPOINT = "https://fridge-worker.arseni-natapov.workers.dev";
    private static final String JOB = "[0-9]{13}_[a-f0-9-]{36}_[0-9-]{10}_(auto|ru|en|text)";
    private static final Object DRAIN_LOCK = new Object();
    private static long clock;
    public FridgeUpload(@NonNull Context context, @NonNull WorkerParameters parameters) { super(context, parameters); }

    static String owner() throws IOException {
        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        if (user == null) throw new IOException("Sign in to your household first.");
        return user.getUid();
    }
    private static String tag(Context ctx, String uid) {
        return "fridge-upload-" + SharedFridge.projectId(ctx) + "-" + UUID.nameUUIDFromBytes(uid.getBytes(StandardCharsets.UTF_8));
    }
    static SharedPreferences prefs(Context ctx, String uid) { return ctx.getSharedPreferences(tag(ctx,uid), Context.MODE_PRIVATE); }
    private static File directory(Context ctx, String uid) throws IOException {
        File dir = new File(ctx.getFilesDir(), tag(ctx,uid));
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("Could not open the fridge outbox.");
        return dir;
    }
    private static String[] jobs(Context ctx, String uid) throws IOException {
        String[] names = directory(ctx,uid).list((dir,name)->name.matches(JOB));
        if (names == null) throw new IOException("Could not read the fridge outbox.");
        Arrays.sort(names);
        return names;
    }
    static synchronized File newJob(Context ctx, String uid, String kind) throws IOException {
        File dir = directory(ctx,uid);
        String[] pending = jobs(ctx,uid);
        if (pending.length > 0) clock = Math.max(clock, Long.parseLong(pending[pending.length-1].substring(0,13)));
        clock = Math.max(clock+1,System.currentTimeMillis());
        return new File(dir,clock+"_"+UUID.randomUUID()+"_"+LocalDate.now()+"_"+kind);
    }
    static void resume(Context ctx, String uid) throws IOException {
        if (jobs(ctx,uid).length == 0) return;
        ExistingWorkPolicy policy = ExistingWorkPolicy.KEEP;
        try {
            for (WorkInfo info : WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(tag(ctx,uid)).get(3,TimeUnit.SECONDS)) {
                if (info.getState() == WorkInfo.State.RUNNING) return;
                if (info.getState() == WorkInfo.State.ENQUEUED && info.getRunAttemptCount() > 0)
                    policy = ExistingWorkPolicy.REPLACE;
            }
        } catch (ExecutionException | TimeoutException ignored) {
            // KEEP will start a drain if no existing one is scheduled.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        }
        schedule(ctx,uid,policy);
    }

    static void schedule(Context ctx, String uid) {
        schedule(ctx,uid,ExistingWorkPolicy.APPEND_OR_REPLACE);
    }

    private static void schedule(Context ctx, String uid, ExistingWorkPolicy policy) {
        OneTimeWorkRequest work = new OneTimeWorkRequest.Builder(FridgeUpload.class)
            .setInputData(new Data.Builder().putString("owner", uid).putString("project", SharedFridge.projectId(ctx)).build())
            .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS).build();
        WorkManager.getInstance(ctx).enqueueUniqueWork(tag(ctx,uid), policy, work);
    }
    static void text(Context ctx, String uid, String text) throws IOException {
        if (text.trim().isEmpty() || text.length() > 3800) throw new IOException("Enter an update of up to 3,800 characters.");
        File job = newJob(ctx,uid,"text");
        File temp = new File(job.getPath()+".part");
        try (FileOutputStream stream = new FileOutputStream(temp)) {
            stream.write(text.getBytes(StandardCharsets.UTF_8));
            stream.getFD().sync();
        }
        Files.move(temp.toPath(),job.toPath());
        schedule(ctx,uid);
    }
    static JSONObject state(Context ctx, String uid) throws Exception {
        String[] blocked = directory(ctx,uid).list((dir,name)->name.matches(JOB+"\\.blocked"));
        Arrays.sort(blocked == null ? new String[0] : blocked);
        String first = blocked == null || blocked.length == 0 ? "" : blocked[0];
        return new JSONObject().put("pending",jobs(ctx,uid).length).put("blocked",first)
            .put("message",prefs(ctx,uid).getString("message",""));
    }
    static String recover(Context ctx, String uid, String filename, boolean remove) throws IOException {
        if (!filename.matches(JOB+"\\.blocked")) throw new IOException("Unknown saved update.");
        File job = new File(directory(ctx,uid), filename);
        String base = filename.substring(0,filename.length()-8);
        File words = base.endsWith("_text") ? job : new File(directory(ctx,uid),base+".words");
        if (remove) {
            Files.deleteIfExists(job.toPath());
            Files.deleteIfExists(words.toPath());
            return "";
        }
        return new String(Files.readAllBytes(words.toPath()),StandardCharsets.UTF_8);
    }
    private static String read(InputStream input) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input,StandardCharsets.UTF_8))) {
            StringBuilder result = new StringBuilder();
            char[] chars = new char[512];
            int n;
            while ((n=reader.read(chars)) != -1) {
                result.append(chars,0,n);
                if (result.length()>8192) throw new IOException("Unexpected worker response.");
            }
            return result.toString();
        }
    }
    private static void send(FirebaseUser user, String id, String day, String words) throws Exception {
        String token = Tasks.await(user.getIdToken(false),30,TimeUnit.SECONDS).getToken();
        if (token == null) throw new IOException("Sign in to your household to send this update.");
        HttpURLConnection conn = (HttpURLConnection)new URL(ENDPOINT + "/updates").openConnection();
        if (!workerAccepted(conn,token,id,day,words)) submitToFirestore(user.getUid(),id,day,words);
    }

    static boolean workerAccepted(HttpURLConnection conn, String token, String id, String day, String words) throws Exception {
        int code;
        String receipt = "";
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(20000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type","application/json");
            conn.setRequestProperty("Authorization","Bearer "+token);
            byte[] data = new JSONObject().put("id",id).put("day",day).put("text",words).toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out=conn.getOutputStream()) { out.write(data); }
            code = conn.getResponseCode();
            if (code == 200 || code == 202) receipt = read(conn.getInputStream());
        } catch (IOException unavailable) {
            // The worker may already have committed the job and lost its response.
            return false;
        } finally { conn.disconnect(); }
        if (code == 408 || code == 429 || code >= 500) return false;
        if (code == 401 || code == 403)
            throw new IOException("Check your household sign-in. Your update is saved for retry.");
        if (code != 200 && code != 202)
            throw new IOException("Worker returned HTTP " + code + ". Your update is saved for retry.");
        JSONObject accepted = new JSONObject(receipt);
        String status = accepted.optString("status");
        if (!id.equals(accepted.optString("id")) || !("queued".equals(status) || "completed".equals(status)))
            throw new IOException("Waiting for the worker to accept this update.");
        return true;
    }

    private static void submitToFirestore(String uid, String id, String day, String words) throws Exception {
        FirebaseFirestore db = FirebaseFirestore.getInstance();
        DocumentReference family = db.collection("households").document("family");
        DocumentReference pending = family.collection("voicePending").document(id);
        DocumentReference event = family.collection("events").document(id);
        try {
            Tasks.await(db.runTransaction(tx -> {
                if (tx.get(event).exists()) return null;
                DocumentSnapshot existing = tx.get(pending);
                if (existing.exists()) {
                    if (!uid.equals(existing.getString("author")) || !day.equals(existing.getString("day"))
                            || !words.equals(existing.getString("text")))
                        throw new FirebaseFirestoreException("Conflicting update ID", FirebaseFirestoreException.Code.ALREADY_EXISTS);
                } else {
                    Map<String,Object> fields = new HashMap<>();
                    fields.put("author", uid);
                    fields.put("day", day);
                    fields.put("text", words);
                    fields.put("received", FieldValue.serverTimestamp());
                    tx.set(pending, fields);
                }
                return null;
            }), 30, TimeUnit.SECONDS);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof FirebaseFirestoreException cause) {
                if (cause.getCode() == FirebaseFirestoreException.Code.PERMISSION_DENIED)
                    throw new IOException("Firebase denied this upload. Check your household sign-in. Your update is saved.");
                if (cause.getCode() == FirebaseFirestoreException.Code.ALREADY_EXISTS)
                    throw new IOException("An update with this ID already exists with different content. Your copy is saved.");
            }
            throw new IOException("Could not confirm the upload with the worker or Firebase. Your update is saved for retry.", error);
        } catch (TimeoutException error) {
            throw new IOException("Still waiting for the shared database. Your update is saved for retry.", error);
        }
    }
    @NonNull @Override public Result doWork() {
        // A rescheduled retry can overlap the previous worker while it finishes a network call.
        synchronized (DRAIN_LOCK) {
            if (isStopped()) return Result.retry();
            return drain();
        }
    }

    private Result drain() {
        Context ctx = getApplicationContext();
        if (!SharedFridge.projectId(ctx).equals(getInputData().getString("project"))) return Result.success();
        String uid = getInputData().getString("owner");
        if (uid == null) return Result.failure();
        SharedPreferences p = prefs(ctx,uid);
        try {
            for (String filename : jobs(ctx,uid)) {
                if (isStopped()) return Result.retry();
                FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
                if (user == null || !uid.equals(user.getUid())) throw new IOException("Sign in to send your saved fridge updates.");
                String[] parts = filename.split("_");
                File job = new File(directory(ctx,uid),filename);
                File transcript = new File(job.getPath()+".words");
                String words;
                if ("text".equals(parts[3])) words = new String(Files.readAllBytes(job.toPath()),StandardCharsets.UTF_8);
                else if (transcript.isFile()) words = new String(Files.readAllBytes(transcript.toPath()),StandardCharsets.UTF_8);
                else {
                    words = FridgeVoice.transcribe(ctx.getAssets(),job,parts[3]);
                    File partial = new File(transcript.getPath()+".part");
                    Files.write(partial.toPath(),words.getBytes(StandardCharsets.UTF_8));
                    Files.move(partial.toPath(),transcript.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                if (words.length()>3800) {
                    Files.move(job.toPath(),new File(job.getPath()+".blocked").toPath());
                    continue;
                }
                if (!words.isEmpty()) send(user,parts[1],parts[2],words);
                Files.deleteIfExists(job.toPath());
                Files.deleteIfExists(transcript.toPath());
                p.edit().putString("message",words.isEmpty() ? "No speech detected." : "Sent to the household queue.").apply();
            }
            return Result.success();
        } catch (Exception e) {
            p.edit().putString("message", e instanceof IOException && e.getMessage()!=null ? e.getMessage() :
                "Upload paused. Your update is saved for retry.").apply();
            return Result.retry();
        }
    }
}
