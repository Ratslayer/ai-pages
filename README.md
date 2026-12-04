# AI Pages

One Android shell for HTML and TypeScript tools. AI Pages owns ChatGPT sign-in, photo selection, tool data, and backup and restore. Home, Settings, and the tools are fetched separately from the APK.

## Install and check sign-in

1. Download **ai-pages-installable** from a successful **Android APK** workflow run on `main`, extract it, and install the APK on Android 9 or newer. Set up the stable signer below before the first install. Use a current Android System WebView.
2. Open **Settings** from Home, tap **Continue with ChatGPT**, and grant **Use your ChatGPT plan**. Return to the app after the browser receives the response.
3. If the browser times out at `127.0.0.1`, tap the **Finish sign-in** checkmark in the browser toolbar. If your browser does not pass the redirect back, copy its full address and use **Paste redirect URL** in AI Pages. The address contains a one-time code for the current attempt.
4. In Settings, tap **Test connection**. A response verifies model access on this device and account.

This uses OpenAI's [Sign in with ChatGPT for local clients](https://developers.openai.com/siwc/token-sharing-open-source). The app has no API-key configuration. Credentials are encrypted with an Android Keystore key.

## Set up APK signing once

From a local checkout, generate an Android signing secret with OpenSSL:

```sh
bash scripts/create-android-signing-secret.sh "$HOME/ai-pages-android-signing.secret"
pbcopy < "$HOME/ai-pages-android-signing.secret"
```

Paste the full file into `AI_PAGES_ANDROID_SIGNING` in the [AI Pages Actions secrets](https://github.com/Ratslayer/ai-pages/settings/secrets/actions). Keep a private backup of the file. Use the same secret for future APKs.

Run [**Android APK**](https://github.com/Ratslayer/ai-pages/actions/workflows/android.yml) on `main` and download **ai-pages-installable**. Switching from the earlier preview APK requires one reinstall and sign-in. After that, install new **ai-pages-installable** APKs over the current app to keep the session and tool data. If you explicitly uninstall, choose **Keep app data** when Android offers it and reinstall with the same signer to retain local data.

## Set up the tool feed

The Android app ships with the [catalog public key](app/src/main/assets/ai-pages-public.txt). It checks the public copy on GitHub on first launch and during refresh. It saves that key after verifying the first signed catalog. Later launches also check for a key change.

The matching private PEM belongs in the [AI Pages Actions secrets](https://github.com/Ratslayer/ai-pages/settings/secrets/actions).

| Secret | Value |
| --- | --- |
| `AI_PAGES_SIGNING_KEY` | The private PEM matching the committed public key. |
| `AI_PAGES_SOURCE_TOKEN` | A fine-grained token for private source repositories with **Contents: Read-only**. Select `Ratslayer/calorie-watcher` for the current catalog. |

1. In [AI Pages Actions](https://github.com/Ratslayer/ai-pages/actions/workflows/publish-catalog.yml), run **Publish catalog** on `main`. It checks that the signing secret matches the committed public key before publishing.
2. Open the app to download the signed catalog. For later updates, tap **Settings → Refresh catalog**.

Changes to the [Home and Settings sources](shell/) or tool registry on `main` trigger **Publish catalog**. Run it manually when a tool changes in its own repo. Home lists the tools in the downloaded catalog. Settings uses the app's native sign-in and update controls. Cached pages work offline. **Recovery** opens the built-in controls for refreshing, importing a signed catalog, and restoring the previous bundle. It also opens at startup if the app has yet to download Home and Settings.

Each Home tile shows the downloaded tool version. Versions start at v1 and increase when that tool's published HTML, JavaScript, or CSS changes.

If you deliberately rotate the signing key, update the secret and the committed public key together, then publish. Existing installations warn and stop accepting updates until you paste the new key from your signing machine into **Configure updates** and refresh. Use the same key file for future APK builds.

Add new pages to [catalog-sources.json](catalog-sources.json). Each source repo uses Node 22 and emits `dist/index.html`, `dist/app.js`, and `dist/style.css` with `npm ci` and `npm run build`. Add a new private source to the read token's repository access. Public sources need only a list entry. The compiled pages are published in the public AI Pages catalog.

To back up one tool, open it and tap **Backup**. Pick an on-device location or a cloud provider available in the Android file picker. **Restore** replaces that tool's JSON state. Tools can export larger private files through the document picker. Treat the exported JSON as private. It includes entries and settings for the tool. It excludes sign-in credentials and photos. It does not sync devices.

## Bridge version 1

A verified tool supplies `index.html`, `app.js`, and `style.css`. The shell serves each tool from its own local HTTPS origin and accepts bridge messages only from the top-level document. The `AiPages` JavaScript object takes JSON strings with a numeric string `id` and a `method`. Replies have the same `id` and either `value` or `error`.

| Method | Input and output |
| --- | --- |
| `storage.read` | Returns the tool's JSON state as a string or `null`. |
| `storage.write` | Takes a `value` string containing a JSON object and saves it locally. |
| `text.pick` | Opens a UTF-8 file. Pass `includePdf: true` on Android 0.2.2+ to also accept selectable-text PDFs. Returns `{name, text}` or `null` on cancellation. |
| `photos.pick` | Opens the Android library or camera and returns whether a photo was selected. |
| `ai.run` | Takes a `prompt` and optional `image: true`. Runs text prompts immediately and asks for confirmation when attaching a photo. Returns the completed response text. |
| `speech.speak` (0.3.3+) | Takes `text` and a BCP 47 `language` tag. Uses an installed offline Android voice. A new request replaces the previous one. Resolves to `spoken`, `stopped`, or `missing-voice`. |
| `speech.stop`, `speech.installVoices` (0.3.3+) | Stop playback or open Android's voice-data installer. |

### Private files and navigation (Android 0.3.0)

Every tool gets a durable private directory keyed by its signed page ID. Paths are relative, including subdirectories. Jobs that replace a whole file can write chunks to a temporary path and publish it with an atomic move.

| Method | Input and output |
| --- | --- |
| `files.available`, `files.list`, `files.size` | Probe support, list names under an optional `path`, or get a file size in bytes (−1 for a missing file). |
| `files.read`, `files.write` | Read up to 192 KiB at a byte `offset` as Base64. Write Base64 `data` at offset zero to replace or at the current length to append. Maximum file size is 64 MiB. |
| `files.move`, `files.remove` | Atomically move `path` to `to`, or remove `path`. |
| `files.pick`, `files.export` | Use the system document picker to copy into or out of `path`. Pass `mime` and an export `name`. Cancellation returns null. |
| `files.downloadDrive` | Download a link-readable Drive `fileId` to `path`, with an optional `maxBytes`. A failed download preserves the previous file. |
| `ui.navigation` | Configure `handlesBack`, `pullToRefresh`, and `refreshing`. The page receives `tool-back` and `tool-refresh` events. |

Tool entries can declare accepted MIME types in the catalogue's optional `accepts` list. AI Pages routes incoming PDFs to a matching tool. Call `text.incoming` to consume a pending document. Both text actions accept a private destination `path` and `pageBreaks: true` to preserve PDF page boundaries as form feeds.

## Build

With JDK 17, Gradle 8.13, and Android SDK platform 36, run `bash tests/check-java.sh` and `gradle lintDebug assembleDebug`. The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

AI Pages 0.3.1 adds PDF Reader to the signed catalogue. Tools can use `files.incoming` with a private destination `path` to copy an incoming document as original bytes. It returns true on success and null when no matching file is pending. Set `zoom: true` in `ui.navigation` to enable WebView pinch zoom. The larger catalogue is published to `feed/catalog-v2.json`; earlier APKs continue receiving their compatible catalogue and PDF import route.

AI Pages 0.3.2 lets tools pass `preferOriginal: true` to `files.pick` and `files.incoming`. For seekable content the result has an opaque tool-scoped `handle` and a `persistent` flag. Use `files.linkSize`, `files.linkRead` (offset and length up to 192 KiB), and `files.unlink` with that handle. The picker can retain a read grant across restarts. External apps can grant session-only access. Non-seekable providers use the existing private-copy result. Unlinking forgets access to the original document.

## Drive Home layout and Family Fridge (0.3.5)
Home defaults to the layout published from the shared Drive design, delivered in the signed catalogue. No per-phone file selection is needed. Edit the existing Drive layout to redesign Home. The publisher uses its mirrored HTML and CSS in `shell/home/ai-pages-home.json` and the signed Home JavaScript. **Recovery → Choose Home layout from Drive** is an optional per-device override. **Use catalog Home** restores the default.

Family Fridge uses Android’s document picker for private household journals. Each device writes its own document. The page can link additional read-only peer journals and refresh while open. Dictation uses the device’s speech recognition service.

Family Fridge voice updates (Android 0.3.9) use the floating microphone on the dashboard and calendar. Tap to record and tap again to send. Recordings also finish at two minutes or when leaving the tool. A bundled multilingual Whisper model transcribes finished clips locally in order. The transcript goes to the existing ChatGPT connection to apply the update. Pending clips resume when Fridge reopens and are deleted after local commit. The model adds about 60 MB before APK compression.
