package app.aipages;

import android.app.Activity;
import android.content.Context;
import android.os.CancellationSignal;
import androidx.credentials.*;
import androidx.credentials.exceptions.GetCredentialException;
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption;
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.FirebaseApp;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.GoogleAuthProvider;
import com.google.firebase.firestore.*;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

final class SharedFridge {
    // The existing signed Android app requests Google ID tokens for this Web OAuth client.
    // The household Firebase project accepts that client in its Google provider settings.
    private static final String GOOGLE_CLIENT_ID = "186439543332-ob4f2ejjhtl65ncja89781g3nnqfknan.apps.googleusercontent.com";
    interface Reply { void send(Object value, String error); }
    private final Activity activity;
    private final ExecutorService io;
    private final Consumer<String> notify;
    private final FirebaseAuth auth;
    private final CollectionReference events;
    private final CancellationSignal cancel = new CancellationSignal();
    private ListenerRegistration listener;
    private boolean closed;

    SharedFridge(Activity activity, ExecutorService io, Consumer<String> notify) {
        if (FirebaseApp.initializeApp(activity) == null)
            throw new IllegalStateException("This build needs the Firebase project configuration.");
        this.activity = activity;
        this.io = io;
        this.notify = notify;
        auth = FirebaseAuth.getInstance();
        events = FirebaseFirestore.getInstance().collection("households").document("family").collection("events");
    }

    static String projectId(Context context) {
        int id = context.getResources().getIdentifier("project_id", "string", context.getPackageName());
        return id == 0 ? "unconfigured" : context.getString(id);
    }

    void handle(String method, JSONObject args, Reply reply) {
        if ("family.signIn".equals(method)) {
            GetCredentialRequest request = new GetCredentialRequest.Builder().addCredentialOption(
                    new GetSignInWithGoogleOption.Builder(GOOGLE_CLIENT_ID).build()).build();
            CredentialManager.create(activity).getCredentialAsync(activity, request, cancel, activity.getMainExecutor(),
                new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
                    public void onError(GetCredentialException e) { reply.send(null, "Google sign-in was not completed."); }
                    public void onResult(GetCredentialResponse result) {
                        if (closed) return;
                        try {
                            String token = GoogleIdTokenCredential.createFrom(result.getCredential().getData()).getIdToken();
                            auth.signInWithCredential(GoogleAuthProvider.getCredential(token, null))
                                .addOnSuccessListener(r -> reply.send(true, null))
                                .addOnFailureListener(e -> reply.send(null, "Google sign-in failed."));
                        } catch (Exception e) { reply.send(null, "Invalid Google sign-in response."); }
                    }
                });
            return;
        }
        if ("family.session".equals(method)) { reply.send(auth.getCurrentUser() != null, null); return; }
        if (auth.getCurrentUser() == null) { reply.send(null, "Sign in to open Family Fridge."); return; }
        io.execute(() -> {
            try {
                QuerySnapshot snapshot = Tasks.await(events.get(Source.SERVER), 20, TimeUnit.SECONDS);
                JSONArray remote = new JSONArray();
                Set<String> existing = new HashSet<>();
                for (DocumentSnapshot doc : snapshot) {
                    existing.add(doc.getId());
                    remote.put(new JSONObject(doc.getString("event")));
                }
                JSONArray local = args.getJSONArray("events");
                WriteBatch batch = events.getFirestore().batch();
                int pending = 0;
                for (int i = 0; i < local.length(); i++) {
                    JSONObject event = local.getJSONObject(i);
                    String id = event.getString("id");
                    if (!existing.add(id)) continue;
                    batch.set(events.document(id), Collections.singletonMap("event", event.toString()));
                    if (++pending == 400) {
                        Tasks.await(batch.commit(), 20, TimeUnit.SECONDS);
                        batch = events.getFirestore().batch();
                        pending = 0;
                    }
                }
                if (pending > 0) Tasks.await(batch.commit(), 20, TimeUnit.SECONDS);
                JSONObject result = new JSONObject().put("events", remote);
                activity.runOnUiThread(() -> {
                    if (closed) return;
                    if (listener == null) listen();
                    reply.send(result, null);
                });
            } catch (Exception e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                boolean denied = cause instanceof FirebaseFirestoreException f &&
                        f.getCode() == FirebaseFirestoreException.Code.PERMISSION_DENIED;
                activity.runOnUiThread(() -> {
                    if (denied) auth.signOut();
                    reply.send(null, denied ? "This Google account is not a household member." : "Could not reach the shared fridge. Please retry.");
                });
            }
        });
    }

    private void listen() {
        listener = events.addSnapshotListener((snapshot, error) -> {
            if (closed) return;
            if (error != null) {
                listener.remove();
                listener = null;
                if (error.getCode() == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                    auth.signOut();
                    notify.accept("fridge-denied");
                }
            } else if (!snapshot.getMetadata().isFromCache() && !snapshot.getMetadata().hasPendingWrites())
                notify.accept("fridge-updated");
        });
    }

    void close() {
        closed = true;
        cancel.cancel();
        if (listener != null) listener.remove();
    }
}
