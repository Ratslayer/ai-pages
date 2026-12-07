package app.aipages;

import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.browser.customtabs.CustomTabsIntent;
import androidx.core.content.FileProvider;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends ComponentActivity {
    private static final int PICK_PHOTO = 1, TAKE_PHOTO = 2, EXPORT = 3, IMPORT = 4, IMPORT_CATALOG = 5, PICK_TEXT = 6, PICK_FILE = 7, EXPORT_FILE = 8, PICK_HOME = 9, CREATE_JOURNAL = 10, PICK_JOURNAL = 11, DICTATE = 12, RECORD_FRIDGE = 13;
    private static final int MAX_DATA = 350_000;
    private static final String FINISH_SIGN_IN = "app.aipages.FINISH_SIGN_IN";
    private static final String SIGN_IN_ACTION_ID = "app.aipages.SIGN_IN_ACTION_ID";
    private static final String CSP = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self'; font-src 'self' data: blob:; "
            + "base-uri 'none'; frame-ancestors 'none'; form-action 'none'";
    private enum Route { HOME, SETTINGS, RECOVERY, TOOL }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService authWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService fileIO = Executors.newSingleThreadExecutor();
    private final ExecutorService voiceWorker = Executors.newSingleThreadExecutor();
    private FridgeVoice fridgeVoice;
    private WebScreen microphoneRequester;
    private Runnable microphoneGranted;
    private Runnable microphoneDenied;
    private PageFeed feed;
    private ChatGpt chat;
    private ChatGpt.SignIn pendingSignIn;
    private PendingIntent finishSignInAction;
    private String signInActionId;
    private boolean signingIn;
    private boolean updating;
    private String status = "";
    private Route route = Route.HOME;
    private WebScreen activePage;
    private Uri incomingPdf;
    private File cameraFile;
    private final OnBackPressedCallback backToHome = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() {
            if (activePage != null && activePage.handlesBack && !activePage.busy) {
                activePage.view.evaluateJavascript("window.dispatchEvent(new Event('tool-back'))",null);
            } else if (activePage == null || !activePage.busy) showHome();
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getOnBackPressedDispatcher().addCallback(this, backToHome);
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            getWindow().getDecorView().setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets padding = insets.getInsets(android.view.WindowInsets.Type.systemBars());
                view.setPadding(padding.left, padding.top, padding.right, padding.bottom);
                return insets;
            });
        }
        if (saved == null) new File(getCacheDir(), "camera/photo.jpg").delete();
        feed = new PageFeed(this);
        chat = new ChatGpt(this);
        if (FINISH_SIGN_IN.equals(getIntent().getAction())) {
            // A recreated process has no live OAuth attempt or PKCE verifier.
            setIntent(new Intent(this, MainActivity.class));
            status = "This sign-in attempt ended. Start sign-in again.";
        }
        acceptPdfIntent(getIntent());
        PageFeed.Catalog catalog = renderLauncher();
        if ((catalog == null || catalog.home() == null) && !feed.hasKeyWarning()) {
            update(feed::refresh);
        } else {
            worker.execute(() -> {
                try {
                    feed.checkSigningKey();
                } catch (CatalogKey.Changed changed) {
                    runOnUiThread(() -> {
                        if (!isDestroyed() && !updating) renderLauncher();
                    });
                } catch (Exception ignored) {
                    // Cached tools stay available offline. Refresh reports network errors.
                }
            });
        }
    }

    private void showHome() {
        route = Route.HOME;
        renderLauncher();
    }

    private void showRecovery() {
        route = Route.RECOVERY;
        renderLauncher();
    }

    private PageFeed.Catalog renderLauncher() {
        if (route == Route.TOOL) return null;
        if (activePage != null) destroyPage();
        backToHome.setEnabled(route != Route.HOME);
        PageFeed.Catalog catalog = null;
        try {
            catalog = feed.cachedCatalog();
        } catch (Exception ignored) {
            // Keep the native update controls available if the cache cannot be read.
        }
        if (incomingPdf != null && catalog != null && !feed.hasKeyWarning()
                && route == Route.HOME && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            java.util.List<PageFeed.Page> handlers = new java.util.ArrayList<>();
            for (PageFeed.Page page : catalog.pages().values())
                if (page.accepts().contains("application/pdf")) handlers.add(page);
            if (handlers.size() == 1) {
                openTool(handlers.get(0));
                return catalog;
            }
            if (handlers.size() > 1) {
                String[] labels = handlers.stream().map(PageFeed.Page::title).toArray(String[]::new);
                new AlertDialog.Builder(this).setTitle("Open document with").setItems(labels,
                        (dialog, index) -> openTool(handlers.get(index))).show();
            }
        }
        if (catalog != null && route != Route.RECOVERY && !feed.hasKeyWarning()) {
            PageFeed.Page page = route == Route.HOME ? catalog.home() : catalog.settings();
            if (page != null && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                if (route == Route.HOME) page = driveHome(page);
                openPage(page, route, catalog);
                if (route == Route.HOME) refreshDriveHome(activePage);
                return catalog;
            }
        }
        renderRecovery(catalog);
        return catalog;
    }

    private SharedPreferences homeLayout() {
        return getSharedPreferences("drive-home-layout", MODE_PRIVATE);
    }

    private PageFeed.Page driveHome(PageFeed.Page page) {
        String layout = homeLayout().getString("layout", "");
        if (layout.isEmpty()) return page;
        try {
            JSONObject design = new JSONObject(layout);
            Map<String,String> assets = new HashMap<>(page.files());
            assets.put("index.html", design.getString("html"));
            assets.put("style.css", design.getString("css"));
            return new PageFeed.Page(page.id(), page.title(), assets, page.accepts());
        } catch (Exception ignored) { return page; }
    }

    private boolean loadDesign(Uri uri) throws Exception {
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            String raw = new String(PageFeed.read(input, 128_000), StandardCharsets.UTF_8);
            JSONObject design = new JSONObject(raw);
            String html = design.getString("html");
            if (design.getInt("schema") != 1 || design.getString("css").isEmpty()
                    || !html.contains("id=\"services\"") || !html.contains("id=\"settings\"")
                    || !html.contains("id=\"status\"") || !html.contains("src=\"app.js\""))
                throw new IOException("Choose an AI Pages Home layout.");
            boolean changed = !raw.equals(homeLayout().getString("layout", ""));
            if (!homeLayout().edit().putString("uri", uri.toString()).putString("layout", raw).commit())
                throw new IOException("Could not cache the Home layout.");
            return changed;
        }
    }

    private void refreshDriveHome(WebScreen screen) {
        String saved = homeLayout().getString("uri", "");
        if (saved.isEmpty()) return;
        fileIO.execute(() -> {
            try {
                if (loadDesign(Uri.parse(saved))) runOnUiThread(() -> {
                    if (activePage == screen && !isDestroyed()) renderLauncher();
                });
            } catch (Exception e) {
                runOnUiThread(() -> { if (activePage == screen) status = "Drive Home unavailable. Using cached layout."; });
            }
        });
    }

    private void renderRecovery(PageFeed.Catalog catalog) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = column();
        scroll.addView(body);
        TextView title = new TextView(this);
        title.setText("AI Pages recovery");
        title.setTextSize(30);
        body.addView(title);
        if (feed.hasKeyWarning()) {
            TextView warning = new TextView(this);
            warning.setText("PUBLIC KEY HAS CHANGED\nTool updates are paused. Make sure you are the one who changed "
                    + "the key. Get it from your own signing setup, then update it in Configure updates.");
            warning.setTextSize(20);
            warning.setTypeface(null, Typeface.BOLD);
            warning.setTextColor(Color.WHITE);
            warning.setBackgroundColor(Color.rgb(160, 20, 20));
            int inset = Math.round(12 * getResources().getDisplayMetrics().density);
            warning.setPadding(inset, inset, inset, inset);
            warning.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE);
            body.addView(warning);
        }
        TextView message = new TextView(this);
        message.setText(status);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(message);
        if (route == Route.RECOVERY && catalog != null && catalog.home() != null && !feed.hasKeyWarning()) {
            addButton(body, "Open Home", this::showHome);
        }
        if (pendingSignIn != null) {
            addButton(body, "Paste redirect URL", this::pasteRedirect);
            addButton(body, "Stop sign-in", () -> close(pendingSignIn));
        } else if (!signingIn) {
            if (chat.connected()) {
                addButton(body, "Test ChatGPT connection", this::testChatConnection).setEnabled(!updating);
                addButton(body, "Disconnect ChatGPT", this::disconnectChat).setEnabled(!updating);
            } else {
                addButton(body, "Continue with ChatGPT", this::beginSignIn).setEnabled(!updating);
            }
        }
        boolean canUpdate = !updating && !signingIn;
        addButton(body, "Choose Home layout from Drive", () ->
                startActivityForResult(document(Intent.ACTION_OPEN_DOCUMENT, "*/*"), PICK_HOME)).setEnabled(canUpdate);
        if (homeLayout().contains("uri")) addButton(body, "Use catalog Home", () -> {
            homeLayout().edit().clear().apply();
            showHome();
        });
        addButton(body, "Configure updates", this::configureFeed).setEnabled(canUpdate);
        addButton(body, updating ? "Working…" : "Refresh catalog", () -> update(feed::refresh)).setEnabled(canUpdate);
        addButton(body, "Import signed catalog", this::chooseCatalog)
                .setEnabled(canUpdate && !feed.hasKeyWarning());
        if (feed.hasPrevious()) {
            addButton(body, "Restore previous bundle", () -> update(() -> {
                feed.restorePrevious();
                return "Restored the previous bundle.";
            })).setEnabled(canUpdate);
        }
        if (catalog == null || catalog.home() == null) {
            TextView help = new TextView(this);
            help.setText(catalog == null ? "Could not open the cached catalog. Check the signing key and refresh."
                    : "Refresh the catalog to download Home and Settings.");
            body.addView(help);
        }
        if (catalog != null) {
            for (PageFeed.Page page : catalog.pages().values()) {
                addButton(body, page.title(), () -> openTool(page)).setEnabled(!signingIn);
            }
        }
        setContentView(scroll);
    }

    private void destroyPage() {
        if (fridgeVoice != null) fridgeVoice.stop();
        if (activePage.dictation != null) activePage.dictation.finish(false);
        if (activePage.fridge != null) activePage.fridge.close();
        releaseSpeech();
        WebView view = activePage.view;
        if (view.getParent() instanceof ViewGroup parent) parent.removeView(view);
        view.destroy();
        activePage = null;
    }

    private void chooseCatalog() {
        try {
            startActivityForResult(document(Intent.ACTION_OPEN_DOCUMENT, "*/*"), IMPORT_CATALOG);
        } catch (ActivityNotFoundException e) {
            toast("No document picker is available.");
        }
    }

    private void configureFeed() {
        LinearLayout fields = column();
        EditText token = secretField("GitHub read token (optional)", 256);
        EditText key = new EditText(this);
        key.setHint("Catalog signing public key");
        key.setText(feed.publicKey());
        fields.addView(token);
        fields.addView(key);
        new AlertDialog.Builder(this).setTitle("Tool updates")
                .setMessage("AI Pages verifies the published key against the key in this app or one you have saved. Enter a replacement only if you changed it yourself. Leave the GitHub token blank for the public catalog.")
                .setView(fields).setNegativeButton("Cancel", null).setPositiveButton("Save", (dialog, button) -> {
                    String credential = token.getText().toString().trim();
                    String publicKey = key.getText().toString().trim();
                    token.setText("");
                    update(() -> {
                        feed.configure(credential, publicKey);
                        return "Update settings saved. Refresh the catalog.";
                    });
                }).show();
    }

    private void beginSignIn() {
        if (signingIn || updating) return;
        signingIn = true;
        status = "Opening ChatGPT sign-in…";
        renderLauncher();
        authWorker.execute(() -> {
            try (ChatGpt.SignIn attempt = chat.beginSignIn()) {
                runOnUiThread(() -> {
                    if (isDestroyed()) {
                        close(attempt);
                        return;
                    }
                    pendingSignIn = attempt;
                    status = "If the browser times out at 127.0.0.1, tap the Finish sign-in checkmark in the browser.";
                    renderLauncher();
                    try {
                        new CustomTabsIntent.Builder().setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                                .setActionButton(finishSignInIcon(), "Finish sign-in", createFinishSignInAction(), true)
                                .build().launchUrl(this, attempt.browserUrl);
                    } catch (ActivityNotFoundException e) {
                        close(attempt);
                    }
                });
                attempt.finish(() -> runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    pendingSignIn = null;
                    clearFinishSignInAction();
                    status = "Browser response received. Connecting to OpenAI…";
                    renderLauncher();
                }));
                finishSignIn("Connected. Tools can use your ChatGPT plan.");
            } catch (Exception e) {
                finishSignIn(message(e, "Could not connect to ChatGPT."));
            }
        });
    }

    private PendingIntent createFinishSignInAction() {
        signInActionId = UUID.randomUUID().toString();
        Intent action = new Intent(this, MainActivity.class).setAction(FINISH_SIGN_IN)
                .putExtra(SIGN_IN_ACTION_ID, signInActionId)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        // Custom Tabs supplies the current URL as the intent data.
        finishSignInAction = PendingIntent.getActivity(this, 0, action,
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_CANCEL_CURRENT);
        return finishSignInAction;
    }

    private void clearFinishSignInAction() {
        if (finishSignInAction != null) finishSignInAction.cancel();
        finishSignInAction = null;
        signInActionId = null;
    }

    private Bitmap finishSignInIcon() {
        int size = Math.round(24 * getResources().getDisplayMetrics().density);
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(size / 24f, size / 24f);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.WHITE);
        paint.setStrokeWidth(2.5f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        canvas.drawLines(new float[]{4, 12, 9, 17, 9, 17, 20, 6}, paint);
        return bitmap;
    }

    private boolean acceptPdfIntent(Intent intent) {
        Uri uri = intent.getData();
        if (!Intent.ACTION_VIEW.equals(intent.getAction()) || uri == null
                || !"content".equals(uri.getScheme()) || !"application/pdf".equals(intent.getType())
                || (getPackageName() + ".photos").equals(uri.getAuthority())) return false;
        incomingPdf = uri;
        return true;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (acceptPdfIntent(intent)) {
            setIntent(intent);
            showHome();
            return;
        }
        if (!FINISH_SIGN_IN.equals(intent.getAction()) || pendingSignIn == null || signInActionId == null
                || !signInActionId.equals(intent.getStringExtra(SIGN_IN_ACTION_ID))) {
            return;
        }
        try {
            Uri url = intent.getData();
            if (url == null) throw new IOException("The browser did not send a redirect URL.");
            pendingSignIn.submitRedirect(url.toString());
            status = "Browser response received. Connecting to OpenAI…";
        } catch (IOException e) {
            status = "The browser did not send the current sign-in redirect. Return to the browser and tap the "
                    + "checkmark at 127.0.0.1, or use Paste redirect URL.";
        }
        renderLauncher();
    }

    private void pasteRedirect() {
        ChatGpt.SignIn attempt = pendingSignIn;
        EditText address = secretField("Full redirect URL", ChatGpt.MAX_CALLBACK_LENGTH);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Finish ChatGPT sign-in")
                .setMessage("Copy the full address from the current browser tab. It contains a one-time code.")
                .setView(address).setNegativeButton("Back", null).setPositiveButton("Continue", null).show();
        dialog.setOnDismissListener(ignored -> address.setText(""));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            try {
                attempt.submitRedirect(address.getText().toString());
                dialog.dismiss();
            } catch (IOException e) {
                address.setError(e.getMessage());
            }
        });
    }

    private void finishSignIn(String result) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            pendingSignIn = null;
            clearFinishSignInAction();
            signingIn = false;
            status = result;
            renderLauncher();
        });
    }

    private void testChatConnection() {
        new AlertDialog.Builder(this).setTitle("Test ChatGPT connection?")
                .setMessage("AI Pages will send a short test prompt using your ChatGPT plan.")
                .setNegativeButton("Cancel", null).setPositiveButton("Send", (dialog, button) -> update(() ->
                        "ChatGPT replied: " + chat.run("Reply with the single word Connected.", null))).show();
    }

    private void disconnectChat() {
        new AlertDialog.Builder(this).setTitle("Disconnect ChatGPT?")
                .setNegativeButton("Cancel", null).setPositiveButton("Disconnect", (dialog, button) -> update(() -> {
                    chat.disconnect();
                    return "ChatGPT disconnected on this phone.";
                })).show();
    }

    private void openTool(PageFeed.Page page) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            status = "Update Android System WebView to open tools.";
            renderLauncher();
            return;
        }
        openPage(page, Route.TOOL, null);
    }

    @SuppressWarnings("SetJavaScriptEnabled")
    private void openPage(PageFeed.Page page, Route destination, PageFeed.Catalog catalog) {
        if (activePage != null) destroyPage();
        route = destination;
        WebScreen screen = new WebScreen(page, destination, catalog);
        activePage = screen;
        backToHome.setEnabled(destination != Route.HOME);
        WebView view = screen.view;
        view.getSettings().setJavaScriptEnabled(true);
        view.getSettings().setDomStorageEnabled(destination == Route.TOOL && page.id().equals("fridge"));
        view.getSettings().setAllowFileAccess(false);
        view.getSettings().setAllowContentAccess(false);
        // Requests are rejected by the interceptor so the synthetic HTTPS origin can still load.
        view.setWebChromeClient(new android.webkit.WebChromeClient());
        view.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView webView, WebResourceRequest request) {
                return true;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView webView, WebResourceRequest request) {
                Uri url = request.getUrl();
                if ("GET".equals(request.getMethod()) && "https".equals(url.getScheme())
                        && screen.host.equals(url.getEncodedAuthority()) && url.getEncodedQuery() == null) {
                    String path = url.getEncodedPath();
                    String name = path != null && path.startsWith("/") ? path.substring(1) : "";
                    String content = page.files().get(name);
                    if (content != null) {
                        String mime = switch (name) {
                            case "index.html" -> "text/html";
                            case "app.js" -> "text/javascript";
                            default -> "text/css";
                        };
                        Map<String, String> headers = new HashMap<>();
                        headers.put("Content-Security-Policy", CSP);
                        headers.put("X-Content-Type-Options", "nosniff");
                        headers.put("Cache-Control", "no-store");
                        return new WebResourceResponse(mime, "UTF-8", 200, "OK", headers,
                                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
                    }
                }
                return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                        Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (destination != Route.TOOL && request.isForMainFrame() && activePage == screen) {
                    status = "Could not open " + page.title() + ".";
                    showRecovery();
                }
            }

            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (activePage == screen) {
                    status = "The page stopped responding. Try opening it again or restore the previous catalog.";
                    showRecovery();
                }
                return true;
            }
        });
        WebViewCompat.addWebMessageListener(view, "AiPages", Collections.singleton(screen.origin),
                (webView, message, origin, main, reply) -> {
                    if (main && screen.origin.equals(origin.toString()) && activePage == screen) {
                        onBridgeMessage(screen, message.getData(), reply);
                    }
                });
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar = new LinearLayout(this);
        if (destination == Route.TOOL) {
            addButton(bar, "Tools", () -> { if (!screen.busy) showHome(); });
            addButton(bar, "Backup", () -> backup(screen));
            addButton(bar, "Restore", () -> restore(screen));
        } else {
            bar.setGravity(Gravity.END);
            addButton(bar, "Recovery", this::showRecovery);
        }
        layout.addView(bar);
        View content = view;
        boolean tool = destination == Route.TOOL;
        if (destination == Route.HOME || tool) {
            SwipeRefreshLayout refresh = new SwipeRefreshLayout(this);
            if(tool)screen.toolRefresh=refresh;
            else screen.catalogRefresh = refresh;
            // WRAP_CONTENT makes WebView use a zero CSS layout height, even when
            // SwipeRefreshLayout measures its child to exactly fill the screen.
            refresh.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            refresh.setColorSchemeColors(Color.rgb(36, 97, 69));
            refresh.setOnChildScrollUpCallback((parent, child) -> view.canScrollVertically(-1));
            refresh.setEnabled(!tool && !signingIn);
            refresh.setRefreshing(!tool && updating);
            refresh.setOnRefreshListener(() -> {
                if(tool) view.evaluateJavascript("window.dispatchEvent(new Event('tool-refresh'))",null);
                else update(feed::refresh);
            });
            content = refresh;
        }
        layout.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(layout);
        view.loadUrl(screen.origin + "/index.html");
    }

    private void onBridgeMessage(WebScreen screen, String data, JavaScriptReplyProxy proxy) {
        if (data == null || data.length() > 6 * MAX_DATA + 10_000) return;
        String id = "";
        try {
            JSONObject request = new JSONObject(data);
            id = request.getString("id");
            if (!id.matches("[0-9]{1,12}")) return;
            if (screen.route != Route.TOOL) {
                onLauncherMessage(screen, request, proxy, id);
                return;
            }
            String method = request.getString("method");
            if (method.startsWith("files.") || method.equals("ui.navigation")) {
                handleFiles(screen, proxy, id, method, request);
                return;
            }
            switch (method) {
                case "speech.speak" -> {
                    if (screen.speech == null) screen.speech = new ToolSpeech(this);
                    String requestId = id;
                    screen.speech.speak(id, request.getString("text"), request.getString("language"),
                            (result, error) -> { if (activePage == screen) reply(proxy, requestId, result, error); });
                }
                case "speech.stop" -> {
                    if (screen.speech != null) screen.speech.stop();
                    reply(proxy, id, true, null);
                }
                case "speech.installVoices" -> {
                    try {
                        startActivity(new Intent(android.speech.tts.TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA));
                        reply(proxy, id, true, null);
                    } catch (ActivityNotFoundException e) {
                        throw new IOException("Open Android text-to-speech settings to install voice data.");
                    }
                }
                case "storage.read" -> reply(proxy, id, screen.data.getString("state", null), null);
                case "storage.write" -> {
                    if (screen.busy && !"fridge".equals(screen.page.id())) throw new IOException("Finish the current action first.");
                    String state = request.getString("value");
                    saveState(screen, state);
                    reply(proxy, id, true, null);
                }
                case "family.createJournal", "family.joinJournal", "family.sync", "family.sharedSync", "family.session", "family.signIn", "family.dictate" -> {
                    if (!"fridge".equals(screen.page.id())) throw new IOException("Unsupported tool action.");
                    familyAction(screen, proxy, id, method, request);
                }
                case "family.queueReady", "family.queueText", "family.queueRecover", "family.queueRecovered", "family.queueState", "family.voiceState", "family.voiceStart", "family.voiceStop", "family.voiceTranscribe", "family.voiceAcknowledge" -> {
                    if (!"fridge".equals(screen.page.id())) throw new IOException("Unsupported tool action.");
                    voiceAction(screen, proxy, id, method, request);
                }
                case "photos.pick" -> {
                    if (screen.busy) throw new IOException("Finish the current action first.");
                    pickPhoto(screen, proxy, id);
                }
                case "text.incoming" -> {
                    if (incomingPdf == null || !screen.page.accepts().contains("application/pdf")) {
                        reply(proxy, id, null, null);
                        return;
                    }
                    if (screen.busy) throw new IOException("Finish the current action first.");
                    Uri uri = incomingPdf;
                    incomingPdf = null;
                    setIntent(new Intent(this, MainActivity.class));
                    screen.busy = true;
                    screen.pageBreaks = request.optBoolean("pageBreaks");
                    screen.textPath = request.optString("path");
                    readDocument(screen, proxy, id, uri, true, request.optString("language", "en"));
                }
                case "text.pick" -> {
                    if (screen.busy) throw new IOException("Finish the current action first.");
                    screen.pageBreaks = request.optBoolean("pageBreaks");
                    screen.textPath = request.optString("path");
                    screen.includePdf = request.optBoolean("includePdf", false);
                    Intent picker = document(Intent.ACTION_OPEN_DOCUMENT, screen.includePdf ? "*/*" : "text/plain");
                    screen.language = request.optString("language", "en");
                    startActivityForResult(picker, PICK_TEXT);
                    screen.textReply = proxy;
                    screen.textId = id;
                    screen.busy = true;
                }
                case "ai.run" -> {
                    if (screen.busy && !"fridge".equals(screen.page.id())) throw new IOException("Finish the current action first.");
                    if (!chat.connected()) throw new IOException("Connect ChatGPT in AI Pages Settings first.");
                    String prompt = request.getString("prompt");
                    if (prompt.trim().isEmpty() || prompt.length() > 8_000) throw new IOException("Invalid prompt.");
                    byte[] photo = request.optBoolean("image") ? screen.photo : null;
                    if (request.optBoolean("image") && photo == null) throw new IOException("Choose a photo first.");
                    boolean fastText = "fast-text".equals(request.optString("profile")) && photo == null;
                    runPrompt(screen, proxy, id, prompt, photo, fastText);
                }
                default -> throw new IOException("Unsupported tool action.");
            }
        } catch (Exception e) {
            reply(proxy, id, null, message(e, "Could not complete the action."));
        }
    }

    private void familyAction(WebScreen screen, JavaScriptReplyProxy proxy, String id,
                              String method, JSONObject args) throws Exception {
        if ("family.sharedSync".equals(method) || "family.signIn".equals(method) || "family.session".equals(method)) {
            if (screen.fridge == null) screen.fridge = new SharedFridge(this, fileIO,
                    event -> { if (activePage == screen) screen.view.evaluateJavascript(
                            "window.dispatchEvent(new Event('" + event + "'))", null); });
            screen.fridge.handle(method, args, (value, error) -> {
                if (activePage == screen) reply(proxy, id, value, error);
            });
            return;
        }
        if (screen.busy) throw new IOException("Finish the current action first.");
        if ("family.sync".equals(method)) {
            fileIO.execute(() -> {
                try {
                    Object value = new FamilyJournals(this).sync(args);
                    runOnUiThread(() -> { if (activePage == screen) reply(proxy, id, value, null); });
                } catch (Exception e) {
                    runOnUiThread(() -> { if (activePage == screen) reply(proxy, id, null, message(e, "Drive unavailable.")); });
                }
            });
            return;
        }
        int code;
        Intent picker;
        if ("family.dictate".equals(method)) {
            if (!android.speech.SpeechRecognizer.isRecognitionAvailable(this))
                throw new IOException("Speech recognition is unavailable. Use keyboard dictation or type your update.");
            screen.textReply = proxy;
            screen.textId = id;
            screen.busy = true;
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, DICTATE);
            else startDictation(screen);
            return;
        } else {
            boolean create = "family.createJournal".equals(method);
            code = create ? CREATE_JOURNAL : PICK_JOURNAL;
            picker = document(create ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT,
                    create ? "application/json" : "*/*");
            if (create) picker.putExtra(Intent.EXTRA_TITLE, "Fridge-" + UUID.randomUUID().toString().substring(0,8) + ".json");
        }
        startActivityForResult(picker, code);
        screen.busy = true;
        screen.textReply = proxy;
        screen.textId = id;
    }

    private void voiceAction(WebScreen screen, JavaScriptReplyProxy proxy, String id,
                             String method, JSONObject args) throws Exception {
        if (fridgeVoice == null) fridgeVoice = new FridgeVoice(this, () -> {
            if (activePage != null && "fridge".equals(activePage.page.id()))
                activePage.view.evaluateJavascript("window.dispatchEvent(new Event('fridge-voice'))", null);
        });
        switch (method) {
            case "family.queueReady", "family.queueText", "family.queueRecover", "family.queueRecovered", "family.queueState" -> {
                String uid = FridgeUpload.owner();
                fileIO.execute(() -> {
                    try {
                        Object result;
                        if ("family.queueReady".equals(method)) {
                            if (FridgeUpload.state(this,uid).getInt("pending") > 0) FridgeUpload.schedule(this,uid);
                            result = FridgeUpload.ready(this,uid);
                        } else if ("family.queueRecover".equals(method) || "family.queueRecovered".equals(method)) {
                            result = FridgeUpload.recover(this,uid,args.getString("clip"),"family.queueRecovered".equals(method));
                        } else {
                            if ("family.queueText".equals(method)) FridgeUpload.text(this,uid,args.getString("text"));
                            result = FridgeUpload.state(this,uid);
                        }
                        runOnUiThread(() -> { if (activePage == screen) reply(proxy,id,result,null); });
                    } catch (Exception e) {
                        runOnUiThread(() -> { if (activePage == screen) reply(proxy,id,null,message(e,"Fridge queue unavailable.")); });
                    }
                });
            }
            case "family.voiceStart" -> {
                String language = args.optString("language", "auto");
                Runnable start = () -> {
                    try {
                        fridgeVoice.start(language, args.optBoolean("cloud") ? FridgeUpload.owner() : null);
                        reply(proxy, id, fridgeVoice.state(), null);
                    } catch (Exception e) { reply(proxy, id, null, message(e, "Could not start the microphone.")); }
                };
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    start.run();
                } else {
                    if (microphoneRequester != null) throw new IOException("Microphone permission is pending.");
                    microphoneRequester = screen;
                    microphoneGranted = start;
                    microphoneDenied = () -> reply(proxy, id, null, "Allow microphone access to record an update.");
                    requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, RECORD_FRIDGE);
                }
            }
            case "family.voiceState" -> reply(proxy, id, fridgeVoice.state(), null);
            case "family.voiceStop" -> {
                fridgeVoice.stop();
                reply(proxy, id, fridgeVoice.state(), null);
            }
            case "family.voiceAcknowledge" -> {
                fridgeVoice.acknowledge(args.getString("clip"));
                reply(proxy, id, true, null);
            }
            case "family.voiceTranscribe" -> {
                String clip = args.getString("clip");
                voiceWorker.execute(() -> {
                    try {
                        String words = fridgeVoice.transcribe(clip);
                        runOnUiThread(() -> { if (activePage == screen) reply(proxy, id, words, null); });
                    } catch (Exception e) {
                        runOnUiThread(() -> { if (activePage == screen) reply(proxy, id, null, message(e, "Transcription failed.")); });
                    }
                });
            }
        }
    }

    private void startDictation(WebScreen screen) {
        JavaScriptReplyProxy proxy = screen.textReply;
        String id = screen.textId;
        screen.textReply = null;
        try {
            screen.dictation = new KitchenDictation(this, text -> {
                screen.dictation = null;
                complete(screen, proxy, id, text, null);
            });
            screen.dictation.start();
        } catch (RuntimeException e) {
            complete(screen, proxy, id, null, "Could not start speech recognition.");
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == RECORD_FRIDGE) {
            if (microphoneRequester != null && activePage == microphoneRequester) {
                if (results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED)
                    microphoneGranted.run();
                else microphoneDenied.run();
            }
            microphoneRequester = null;
            microphoneGranted = null;
            microphoneDenied = null;
            return;
        }
        if (request != DICTATE || activePage == null || activePage.textReply == null) return;
        if (results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED)
            startDictation(activePage);
        else {
            complete(activePage, activePage.textReply, activePage.textId, null, "Microphone access is needed for dictation.");
            activePage.textReply = null;
        }
    }

    private void handleFiles(WebScreen screen, JavaScriptReplyProxy proxy, String id, String method, JSONObject args) throws Exception {
        if ("ui.navigation".equals(method)) {
            screen.handlesBack = args.optBoolean("handlesBack");
            if (args.has("zoom")) {
                screen.view.getSettings().setBuiltInZoomControls(args.getBoolean("zoom"));
                screen.view.getSettings().setDisplayZoomControls(false);
                screen.view.getSettings().setUseWideViewPort(args.getBoolean("zoom"));
            }
            boolean enabled = args.optBoolean("pullToRefresh");
            screen.toolRefresh.setEnabled(enabled);
            screen.toolRefresh.setRefreshing(enabled && args.optBoolean("refreshing"));
            reply(proxy,id,true,null);
            return;
        }
        if ("files.incoming".equals(method)) {
            Uri uri = incomingPdf;
            if (uri == null || !screen.page.accepts().contains(getIntent().getType())) {
                reply(proxy, id, null, null);
                return;
            }
            if (screen.busy) throw new IOException("Finish the current action first.");
            screen.busy = true;
            fileIO.execute(() -> {
                try {
                    Object value = receiveFile(screen, args, uri);
                    runOnUiThread(() -> {
                        if (activePage == screen && incomingPdf == uri) {
                            incomingPdf = null;
                            setIntent(new Intent(this, MainActivity.class));
                        }
                        complete(screen, proxy, id, value, null);
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> complete(screen, proxy, id, null, message(e, "Could not open document.")));
                }
            });
            return;
        }
        if ("files.pick".equals(method) || "files.export".equals(method)) {
            if(screen.busy) throw new IOException("Finish the current action first.");
            boolean picking = "files.pick".equals(method);
            String mime = args.optString("mime","application/octet-stream");
            Intent intent = picking ? document(Intent.ACTION_OPEN_DOCUMENT,mime) :
                    document(Intent.ACTION_CREATE_DOCUMENT,mime).putExtra(Intent.EXTRA_TITLE,args.getString("name"));
            startActivityForResult(intent,picking ? PICK_FILE : EXPORT_FILE);
            screen.textReply=proxy;screen.textId=id;screen.fileArgs=args;screen.busy=true;
            return;
        }
        fileIO.execute(() -> {
            try {
                StorageUpgrade.run(this);
                Object value = switch (method) {
                    case "files.linkSize", "files.linkRead", "files.unlink" -> screen.links.perform(method,args);
                    default -> screen.files.perform(method,args);
                };
                runOnUiThread(() -> { if(activePage==screen) reply(proxy,id,value,null); });
            } catch(Exception e){
                runOnUiThread(() -> { if(activePage==screen) reply(proxy,id,null,message(e,"File operation failed.")); });
            }
        });
    }

    private void onLauncherMessage(WebScreen screen, JSONObject request, JavaScriptReplyProxy proxy, String id)
            throws Exception {
        String method = request.getString("method");
        if (screen.route == Route.HOME) {
            switch (method) {
                case "home.services" -> {
                    JSONArray services = new JSONArray();
                    for (PageFeed.Page page : screen.catalog.pages().values()) {
                        services.put(new JSONObject().put("id", page.id()).put("title", page.title()));
                    }
                    reply(proxy, id, services, null);
                }
                case "home.openTool" -> {
                    if (signingIn) throw new IOException("Finish connecting ChatGPT in Settings first.");
                    PageFeed.Page page = screen.catalog.pages().get(request.getString("serviceId"));
                    if (page == null) throw new IOException("This tool is not in the downloaded catalog.");
                    reply(proxy, id, true, null);
                    openTool(page);
                }
                case "home.openSettings" -> {
                    reply(proxy, id, true, null);
                    route = Route.SETTINGS;
                    renderLauncher();
                }
                default -> throw new IOException("Unsupported Home action.");
            }
            return;
        }

        if ("settings.state".equals(method)) {
            JSONObject state = new JSONObject().put("connected", chat.connected()).put("signingIn", signingIn)
                    .put("canFinishSignIn", pendingSignIn != null).put("updating", updating).put("status", status);
            reply(proxy, id, state, null);
            return;
        }
        if ("settings.openHome".equals(method)) {
            reply(proxy, id, true, null);
            showHome();
            return;
        }
        if ("settings.pasteRedirect".equals(method) || "settings.stopSignIn".equals(method)) {
            if (pendingSignIn == null) throw new IOException("There is no sign-in attempt to finish.");
            if ("settings.pasteRedirect".equals(method)) pasteRedirect();
            else close(pendingSignIn);
            reply(proxy, id, true, null);
            return;
        }
        if (updating || signingIn) throw new IOException("Finish the current action first.");

        switch (method) {
            case "settings.signIn" -> {
                if (chat.connected()) throw new IOException("ChatGPT is already connected.");
                reply(proxy, id, true, null);
                beginSignIn();
                return;
            }
            case "settings.testConnection" -> testChatConnection();
            case "settings.disconnect" -> disconnectChat();
            case "settings.refresh" -> {
                reply(proxy, id, true, null);
                update(feed::refresh);
                return;
            }
            case "settings.importCatalog" -> chooseCatalog();
            case "settings.configureUpdates" -> configureFeed();
            default -> throw new IOException("Unsupported Settings action.");
        }
        reply(proxy, id, true, null);
    }

    private void runPrompt(WebScreen screen, JavaScriptReplyProxy proxy, String id, String prompt, byte[] photo, boolean fastText) {
        boolean modal = !"fridge".equals(screen.page.id());
        if (modal) screen.busy = true;
        SharedFridge.Reply result = (value, error) -> {
            if (modal) screen.busy = false;
            if (activePage == screen) reply(proxy, id, value, error);
        };
        Runnable send = () -> worker.execute(() -> {
            try {
                String output = chat.run(prompt, photo, fastText);
                runOnUiThread(() -> result.send(output, null));
            } catch (Exception e) {
                runOnUiThread(() -> result.send(null, message(e, "ChatGPT request failed.")));
            }
        });
        if (photo == null) {
            send.run();
            return;
        }
        Runnable cancel = () -> result.send(null, "Request canceled.");
        new AlertDialog.Builder(this).setTitle("Send photo to ChatGPT?")
                .setMessage(screen.page.title() + " will send the selected photo and a prompt.")
                .setNegativeButton("Cancel", (dialog, button) -> cancel.run()).setOnCancelListener(d -> cancel.run())
                .setPositiveButton("Send", (dialog, button) -> send.run()).show();
    }

    private void pickPhoto(WebScreen screen, JavaScriptReplyProxy proxy, String id) {
        screen.busy = true;
        screen.photoReply = proxy;
        screen.photoId = id;
        new AlertDialog.Builder(this).setTitle("Choose a photo")
                .setItems(new String[]{"Photo library", "Camera"}, (dialog, choice) -> {
                    try {
                        if (choice == 0) {
                            startActivityForResult(document(Intent.ACTION_OPEN_DOCUMENT, "image/*"), PICK_PHOTO);
                        } else {
                            cameraFile = new File(getCacheDir(), "camera/photo.jpg");
                            File parent = cameraFile.getParentFile();
                            if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot prepare camera.");
                            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".photos", cameraFile);
                            Intent capture = new Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                                    .putExtra(MediaStore.EXTRA_OUTPUT, uri)
                                    .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            capture.setClipData(android.content.ClipData.newRawUri("photo", uri));
                            startActivityForResult(capture, TAKE_PHOTO);
                        }
                    } catch (Exception e) {
                        deleteCameraFile();
                        finishPhoto(screen, false, "Could not open the photo source.");
                    }
                }).setOnCancelListener(dialog -> finishPhoto(screen, false, null)).show();
    }

    private Object receiveFile(WebScreen screen, JSONObject args, Uri uri) throws Exception {
        if (args.optBoolean("preferOriginal")) {
            JSONObject link = screen.links.link(uri);
            if (link != null) return link;
        }
        importFile(screen, args.getString("path"), uri);
        return true;
    }

    private void importFile(WebScreen screen, String path, Uri uri) throws IOException {
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("Could not open document.");
            screen.files.copyIn(path, input, ToolFiles.LIMIT);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        Uri uri = data == null ? null : data.getData();
        if (request == PICK_HOME) {
            if (result == RESULT_OK && uri != null) update(() -> {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                loadDesign(uri);
                return "Drive Home layout connected.";
            });
            return;
        }
        if (request == IMPORT_CATALOG) {
            if (result == RESULT_OK && uri != null) {
                update(() -> {
                    try (InputStream input = getContentResolver().openInputStream(uri)) {
                        return feed.importCatalog(input);
                    }
                });
            }
            return;
        }
        WebScreen screen = route == Route.TOOL ? activePage : null;
        if (request == CREATE_JOURNAL || request == PICK_JOURNAL) {
            if (screen == null || screen.textReply == null) return;
            JavaScriptReplyProxy proxy = screen.textReply;
            String id = screen.textId;
            screen.textReply = null;
            screen.textId = null;
            if (result != RESULT_OK || uri == null) {
                complete(screen, proxy, id, null, null);
            } else fileIO.execute(() -> {
                try {
                    new FamilyJournals(this).connect(uri, request == CREATE_JOURNAL);
                    runOnUiThread(() -> complete(screen, proxy, id, true, null));
                } catch (Exception e) {
                    runOnUiThread(() -> complete(screen, proxy, id, null, message(e, "Could not connect journal.")));
                }
            });
            return;
        }
        if (request == PICK_FILE || request == EXPORT_FILE) {
            if(screen==null || screen.textReply==null || screen.fileArgs==null)return;
            JavaScriptReplyProxy proxy=screen.textReply;String id=screen.textId;JSONObject args=screen.fileArgs;
            screen.textReply=null;screen.textId=null;screen.fileArgs=null;
            if(result!=RESULT_OK || uri==null){complete(screen,proxy,id,null,null);return;}
            fileIO.execute(() -> {
                try {
                    Object value;
                    StorageUpgrade.run(this);
                    if(request==PICK_FILE){
                        value=receiveFile(screen,args,uri);
                    }else{
                        // Export to a fresh document. A provider may truncate an existing file
                        // before a failed or interrupted stream can be recovered.
                        try(InputStream existing=getContentResolver().openInputStream(uri)){
                            if(existing!=null && existing.read()!=-1)throw new IOException("Choose a new filename to keep the existing snapshot readable.");
                        }
                        try(OutputStream out=getContentResolver().openOutputStream(uri,"wt")){
                            if(out==null)throw new IOException("Could not create export.");
                            screen.files.copyOut(args.getString("path"),out);
                        }
                        value=true;
                    }
                    runOnUiThread(() -> complete(screen,proxy,id,value,null));
                } catch(Exception e){runOnUiThread(() -> complete(screen,proxy,id,null,message(e,"Could not transfer the file.")));}
            });
            return;
        }
        if (request == PICK_TEXT) {
            if (screen == null || screen.textReply == null) return;
            JavaScriptReplyProxy proxy = screen.textReply;
            String id = screen.textId;
            screen.textReply = null;
            screen.textId = null;
            if (result != RESULT_OK || uri == null) {
                complete(screen, proxy, id, null, null);
                return;
            }
            readDocument(screen, proxy, id, uri, screen.includePdf, screen.language);
            return;
        }
        if (request == PICK_PHOTO || request == TAKE_PHOTO) {
            if (screen == null || result != RESULT_OK || (uri == null && request == PICK_PHOTO)
                    || (cameraFile == null && request == TAKE_PHOTO)) {
                deleteCameraFile();
                if (screen != null) finishPhoto(screen, false, null);
                return;
            }
            ImageDecoder.Source source = request == TAKE_PHOTO ? ImageDecoder.createSource(cameraFile)
                    : ImageDecoder.createSource(getContentResolver(), uri);
            worker.execute(() -> {
                try {
                    byte[] bytes = resize(source);
                    runOnUiThread(() -> {
                        screen.photo = bytes;
                        finishPhoto(screen, true, null);
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> finishPhoto(screen, false, "Could not read the photo."));
                } finally {
                    if (request == TAKE_PHOTO) deleteCameraFile();
                }
            });
        } else if (screen != null && (request == EXPORT || request == IMPORT)) {
            if (result != RESULT_OK || uri == null) {
                screen.busy = false;
                return;
            }
            worker.execute(() -> transfer(screen, request, uri));
        }
    }

    private void readDocument(WebScreen screen, JavaScriptReplyProxy proxy, String id, Uri uri,
                              boolean allowPdf, String language) {
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Opening document")
                .setMessage("Reading the file…").setNegativeButton("Cancel", (d, which) -> cancelled.set(true))
                .setOnCancelListener(d -> cancelled.set(true)).show();
        worker.execute(() -> {
            try (java.io.BufferedInputStream input = new java.io.BufferedInputStream(java.util.Objects.requireNonNull(getContentResolver().openInputStream(uri)))) {
                String name = "Text file";
                String column = android.provider.OpenableColumns.DISPLAY_NAME;
                try (android.database.Cursor cursor = getContentResolver().query(uri, new String[]{column}, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
                }
                input.mark(1024);
                byte[] header = new byte[1024];
                int headerSize = input.read(header);
                input.reset();
                boolean pdf = allowPdf && (new String(header, 0, Math.max(0, headerSize), StandardCharsets.ISO_8859_1).contains("%PDF-")
                        || "application/pdf".equals(getContentResolver().getType(uri))
                        || name.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf"));
                String text;
                if (pdf) {
                    com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(getApplicationContext());
                    byte[] bytes = PageFeed.read(input, 32 * 1024 * 1024);
                    try (PdfOcr ocr = new PdfOcr(this, language, bytes)) {
                        text = PdfText.extract(bytes, (page, total) -> {
                            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                                throw new IOException("Import cancelled.");
                            }
                            runOnUiThread(() -> dialog.setMessage("Recognizing page " + (page + 1) + " of " + total + "…"));
                            return ocr.read(page);
                        }, screen.pageBreaks ? "\f" : "\n\n");
                    }
                } else {
                    if (allowPdf && !name.toLowerCase(java.util.Locale.ROOT).endsWith(".txt")
                            && !"text/plain".equals(getContentResolver().getType(uri))) {
                        throw new IOException("Choose a PDF or a UTF-8 .txt file.");
                    }
                    text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(
                            PageFeed.read(input, 4 * 1024 * 1024))).toString();
                }
                if (cancelled.get()) throw new IOException("Import cancelled.");
                JSONObject file = new JSONObject().put("name", name);
                if (screen.textPath.isEmpty()) file.put("text", text);
                else {
                    StorageUpgrade.run(this);
                    screen.files.copyIn(screen.textPath,new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)),ToolFiles.LIMIT);
                    file.put("path",screen.textPath);
                }
                runOnUiThread(() -> { dialog.dismiss(); complete(screen, proxy, id, file, null); });
            } catch (Exception e) {
                runOnUiThread(() -> { dialog.dismiss(); complete(screen, proxy, id, null, message(e, "Could not read this document.")); });
            }
        });
    }

    private void backup(WebScreen screen) {
        if (screen.busy) return;
        chooseBackup(screen, document(Intent.ACTION_CREATE_DOCUMENT, "application/json")
                .putExtra(Intent.EXTRA_TITLE, screen.page.id() + "-backup.json"), EXPORT);
    }

    private void restore(WebScreen screen) {
        if (screen.busy) return;
        new AlertDialog.Builder(this).setTitle("Replace this tool’s local data?")
                .setMessage("Restoring a backup replaces the current data for " + screen.page.title() + ".")
                .setNegativeButton("Cancel", null).setPositiveButton("Choose backup", (dialog, button) ->
                        chooseBackup(screen, document(Intent.ACTION_OPEN_DOCUMENT, "application/json"), IMPORT)).show();
    }

    private void chooseBackup(WebScreen screen, Intent intent, int request) {
        try {
            screen.busy = true;
            startActivityForResult(intent, request);
        } catch (ActivityNotFoundException e) {
            screen.busy = false;
            toast("No file picker is available.");
        }
    }

    private void transfer(WebScreen screen, int request, Uri uri) {
        String result;
        try {
            if (request == EXPORT) {
                JSONObject backup = new JSONObject().put("version", 1).put("tool", screen.page.id())
                        .put("data", new JSONObject(screen.data.getString("state", "{}")));
                try (OutputStream output = getContentResolver().openOutputStream(uri, "wt")) {
                    if (output == null) throw new IOException("Could not open the backup file.");
                    output.write(backup.toString().getBytes(StandardCharsets.UTF_8));
                }
                result = "Backup saved.";
            } else {
                try (InputStream input = getContentResolver().openInputStream(uri)) {
                    JSONObject backup = new JSONObject(new String(PageFeed.read(input, MAX_DATA + 1024),
                            StandardCharsets.UTF_8));
                    if (backup.getInt("version") != 1 || !screen.page.id().equals(backup.getString("tool"))) {
                        throw new IOException("This backup belongs to another tool or version.");
                    }
                    saveState(screen, backup.getJSONObject("data").toString());
                }
                result = "Backup restored.";
            }
        } catch (Exception e) {
            result = message(e, "Could not process the backup.");
        }
        String notification = result;
        runOnUiThread(() -> {
            if (isDestroyed() || activePage != screen) return;
            screen.busy = false;
            if (request == IMPORT && "Backup restored.".equals(notification)) {
                openTool(screen.page);
            }
            toast(notification);
        });
    }

    private static void saveState(WebScreen screen, String state) throws Exception {
        if (state.getBytes(StandardCharsets.UTF_8).length > MAX_DATA) throw new IOException("Tool storage limit reached.");
        JSONObject value = new JSONObject(state);
        if (!screen.data.edit().putString("state", value.toString()).commit()) {
            throw new IOException("Could not save tool data.");
        }
    }

    private void finishPhoto(WebScreen screen, boolean selected, String error) {
        JavaScriptReplyProxy proxy = screen.photoReply;
        screen.photoReply = null;
        if (proxy != null) complete(screen, proxy, screen.photoId, selected, error);
    }

    private void complete(WebScreen screen, JavaScriptReplyProxy proxy, String id, Object value, String error) {
        screen.busy = false;
        if (!isDestroyed() && activePage == screen) reply(proxy, id, value, error);
    }

    private static void reply(JavaScriptReplyProxy proxy, String id, Object value, String error) {
        try {
            JSONObject response = new JSONObject().put("id", id);
            if (error != null) response.put("error", error);
            else response.put("value", value == null ? JSONObject.NULL : value);
            proxy.postMessage(response.toString());
        } catch (Exception ignored) {
            // The tool may have closed before the request completed.
        }
    }

    private static Bitmap decode(ImageDecoder.Source source) throws IOException {
        return ImageDecoder.decodeBitmap(source, (decoder, info, ignored) -> {
            int width = info.getSize().getWidth();
            int height = info.getSize().getHeight();
            double scale = Math.min(1.0, 1_200.0 / Math.max(width, height));
            decoder.setTargetSize(Math.max(1, (int) (width * scale)), Math.max(1, (int) (height * scale)));
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });
    }

    private static byte[] resize(ImageDecoder.Source source) throws IOException {
        Bitmap bitmap = decode(source);
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, bytes)) throw new IOException("Cannot prepare photo.");
            return bytes.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }

    private void deleteCameraFile() {
        if (cameraFile != null) {
            cameraFile.delete();
            cameraFile = null;
        }
    }

    private static Intent document(String action, String mime) {
        return new Intent(action).addCategory(Intent.CATEGORY_OPENABLE).setType(mime);
    }

    private interface Work { String run() throws Exception; }

    private void update(Work work) {
        if (updating) return;
        updating = true;
        status = "Working…";
        if (activePage != null && activePage.catalogRefresh != null) {
            activePage.catalogRefresh.setRefreshing(true);
        } else {
            renderLauncher();
        }
        worker.execute(() -> {
            String result;
            try {
                result = work.run();
            } catch (Exception e) {
                result = message(e, "The action could not be completed.");
            }
            String done = result;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                updating = false;
                status = done;
                if (activePage != null && activePage.catalogRefresh != null) {
                    activePage.catalogRefresh.setRefreshing(false);
                    toast(done);
                }
                renderLauncher();
            });
        });
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        view.setPadding(padding, padding, padding, padding);
        return view;
    }

    private Button addButton(LinearLayout layout, String text, Runnable click) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(view -> click.run());
        layout.addView(button);
        return button;
    }

    private EditText secretField(String hint, int max) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setSingleLine();
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return field;
    }

    private static String message(Exception e, String fallback) {
        return e instanceof IOException && e.getMessage() != null ? e.getMessage() : fallback;
    }

    private void toast(String text) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show();
    }

    private static void close(ChatGpt.SignIn attempt) {
        if (attempt != null) {
            try { attempt.close(); } catch (IOException ignored) { }
        }
    }

    private void releaseSpeech() {
        if (activePage != null && activePage.speech != null) {
            activePage.speech.close();
            activePage.speech = null;
        }
    }

    @Override protected void onStop() {
        if (fridgeVoice != null) fridgeVoice.stop();
        releaseSpeech();
        super.onStop();
    }

    @Override protected void onDestroy() {
        clearFinishSignInAction();
        close(pendingSignIn);
        if (activePage != null) destroyPage();
        deleteCameraFile();
        voiceWorker.shutdown();
        authWorker.shutdownNow();
        worker.shutdownNow();
        fileIO.shutdown();
        super.onDestroy();
    }

    private final class WebScreen {
        final PageFeed.Page page;
        final Route route;
        final PageFeed.Catalog catalog;
        final WebView view = new WebView(MainActivity.this);
        final SharedPreferences data;
        final String host;
        final String origin;
        SwipeRefreshLayout catalogRefresh;
        SwipeRefreshLayout toolRefresh;
        boolean handlesBack;
        ToolSpeech speech;
        KitchenDictation dictation;
        SharedFridge fridge;
        final ToolFiles files;
        final DocumentLinks links;
        boolean busy;
        byte[] photo;
        JavaScriptReplyProxy photoReply;
        String photoId;
        JavaScriptReplyProxy textReply;
        String textId;
        boolean pageBreaks;
        String textPath;
        JSONObject fileArgs;
        boolean includePdf;
        String language;

        WebScreen(PageFeed.Page page, Route route, PageFeed.Catalog catalog) {
            this.page = page;
            this.route = route;
            this.catalog = catalog;
            links = route == Route.TOOL ? new DocumentLinks(MainActivity.this,page.id()) : null;
            files = route == Route.TOOL ? new ToolFiles(new File(getFilesDir(),"tools/" + page.id())) : null;
            String storage = "tool-" + page.id();
            if (route == Route.TOOL && "fridge".equals(page.id())) storage += "-" + SharedFridge.projectId(MainActivity.this);
            data = route == Route.TOOL ? getSharedPreferences(storage, MODE_PRIVATE) : null;
            host = page.id() + (route == Route.TOOL ? ".ai-pages.invalid" : ".shell.ai-pages.invalid");
            origin = "https://" + host;
        }
    }
}
