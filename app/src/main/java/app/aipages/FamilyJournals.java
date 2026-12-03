package app.aipages;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** Each installation writes one user-created document and only reads the other members' files. */
final class FamilyJournals {
    private final Context context;
    private final SharedPreferences links;
    FamilyJournals(Context context) {
        this.context = context;
        links = context.getSharedPreferences("family-journals", Context.MODE_PRIVATE);
    }

    private JSONArray read(Uri uri) throws Exception {
        try (InputStream stream = context.getContentResolver().openInputStream(uri)) {
            JSONObject journal = new JSONObject(new String(PageFeed.read(stream, 400_000), StandardCharsets.UTF_8));
            if (!"family-fridge-v1".equals(journal.getString("format"))) throw new IOException("Choose a Family Fridge journal.");
            return journal.getJSONArray("events");
        }
    }

    private void write(Uri uri, JSONArray events) throws Exception {
        byte[] bytes = new JSONObject().put("format","family-fridge-v1").put("events",events)
                .toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 400_000) throw new IOException("Family journal is full.");
        try (OutputStream out = context.getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException("Could not open the Drive journal for writing.");
            out.write(bytes);
        }
    }

    void connect(Uri uri, boolean own) throws Exception {
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if (own) flags |= Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        context.getContentResolver().takePersistableUriPermission(uri, flags);
        if (own) {
            try (InputStream input = context.getContentResolver().openInputStream(uri)) {
                if (input == null || input.read() != -1) throw new IOException("Create a new, empty journal for this device.");
            }
            write(uri, new JSONArray());
            links.edit().putString("own", uri.toString()).remove("published").apply();
        } else {
            if (uri.toString().equals(links.getString("own",""))) throw new IOException("Choose another device’s journal.");
            read(uri);
            Set<String> peers = new HashSet<>(links.getStringSet("peers", java.util.Collections.emptySet()));
            peers.add(uri.toString());
            links.edit().putStringSet("peers", peers).apply();
        }
    }

    JSONObject sync(JSONObject args) throws Exception {
        String own = links.getString("own", "");
        JSONArray local = args.getJSONArray("events");
        String revision = local.length() == 0 ? "" : local.getJSONObject(local.length()-1).getString("id");
        if (!own.isEmpty() && !revision.equals(links.getString("published", ""))) {
            write(Uri.parse(own), local);
            links.edit().putString("published", revision).apply();
        }
        JSONArray journals = new JSONArray();
        Set<String> peers = links.getStringSet("peers", java.util.Collections.emptySet());
        int failed = 0;
        for (String peer : peers) {
            try { journals.put(read(Uri.parse(peer))); } catch (Exception e) { failed++; }
        }
        return new JSONObject().put("connected", !own.isEmpty()).put("peers", peers.size())
                .put("unavailable", failed).put("journals", journals);
    }
}
