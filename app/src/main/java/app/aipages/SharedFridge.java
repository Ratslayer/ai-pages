package app.aipages;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** The signed Fridge page supplies the deployment ID so it can move without an APK update. */
final class SharedFridge {
    static JSONObject sync(JSONObject args) throws Exception {
        String deployment = args.getString("deployment");
        if (!deployment.matches("[A-Za-z0-9_-]{20,180}")) throw new IOException("Invalid Fridge deployment.");
        URL url = new URL("https://script.google.com/macros/s/" + deployment + "/exec");
        byte[] body = new JSONObject().put("events", args.getJSONArray("events")).toString()
                .getBytes(StandardCharsets.UTF_8);
        for (int hop = 0; hop < 3; hop++) {
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            try {
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(25000);
                conn.setUseCaches(false);
                conn.setInstanceFollowRedirects(false);
                if (hop == 0) {
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    try (OutputStream out = conn.getOutputStream()) { out.write(body); }
                }
                int status = conn.getResponseCode();
                if (status == 302 || status == 303) {
                    String location = conn.getHeaderField("Location");
                    if (location == null) throw new IOException("Missing Fridge response.");
                    url = new URL(location);
                    if (!"https".equals(url.getProtocol()) || !"script.googleusercontent.com".equals(url.getAuthority()))
                        throw new IOException("Unexpected Fridge redirect.");
                    continue;
                }
                if (status != 200) throw new IOException("Fridge sync returned HTTP " + status + ".");
                try (InputStream in = conn.getInputStream()) {
                    JSONObject result = new JSONObject(new String(PageFeed.read(in, 400000), StandardCharsets.UTF_8));
                    if (result.has("error")) throw new IOException(result.getString("error"));
                    result.getJSONArray("events");
                    return result;
                }
            } finally { conn.disconnect(); }
        }
        throw new IOException("Fridge sync could not finish.");
    }
}
