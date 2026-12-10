package app.closeread;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.provider.OpenableColumns;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Close Read runs as a web page bundled in the app (assets/www/index.html).
 * It is served from https://appassets.androidplatform.net so storage
 * (localStorage, IndexedDB) and the clipboard work like on a normal site.
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + HOST + "/assets/www/index.html";
    private static final int REQ_PICK = 1;
    private static final int REQ_SAVE = 2;
    private static final int REQ_LINK = 3;
    private static final String PREF_SYNC_URI = "syncUri";
    private static final String PREF_SYNC_NAME = "syncName";
    /**
     * Self-update: the app downloads the newest index.html from this address.
     * It is the same file the APK is built from, in a public GitHub repository.
     */
    private static final String UPDATE_URL =
            "https://raw.githubusercontent.com/rvssingh2010/close-read/main/app/src/main/assets/www/index.html";
    private static final String MARKER = "name=\"closeread-app\"";

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private String pendingSaveText;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("closeread", MODE_PRIVATE);
        web = new WebView(this);
        web.setBackgroundColor(0xFFFFFFFF);
        setContentView(web);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .setDomain(HOST)
                .addPathHandler("/assets/", new UpdatablePathHandler())
                .build();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            private boolean checked = false;
            @Override
            public void onPageFinished(WebView view, String url) {
                if (!checked) { checked = true; checkForUpdate(false); }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (HOST.equals(url.getHost())) return false;
                // External links (e.g. links inside a book) open in the browser.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, url));
                } catch (ActivityNotFoundException ignored) { }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                // The system picker lists Google Drive alongside files on the phone.
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                try {
                    startActivityForResult(intent, REQ_PICK);
                } catch (ActivityNotFoundException e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");

        if (savedInstanceState != null) {
            web.restoreState(savedInstanceState);
        } else {
            web.loadUrl(START_URL);
        }
    }

    /** Serves the downloaded index.html when there is one; everything else comes from the APK's assets. */
    private class UpdatablePathHandler implements WebViewAssetLoader.PathHandler {
        private final WebViewAssetLoader.AssetsPathHandler assets = new WebViewAssetLoader.AssetsPathHandler(MainActivity.this);
        @Override
        public WebResourceResponse handle(String path) {
            if ("www/index.html".equals(path)) {
                File f = updatedFile();
                if (f.exists() && f.length() > 0) {
                    try {
                        WebResourceResponse r = new WebResourceResponse("text/html", "utf-8", new FileInputStream(f));
                        java.util.Map<String, String> h = new java.util.HashMap<>();
                        h.put("Cache-Control", "no-store");
                        r.setResponseHeaders(h);
                        return r;
                    } catch (Exception ignored) { }
                }
            }
            return assets.handle(path);
        }
    }

    private File updatedFile() { return new File(new File(getFilesDir(), "www"), "index.html"); }

    private String currentHtml() {
        try {
            File f = updatedFile();
            InputStream in = f.exists() ? new FileInputStream(f) : getAssets().open("www/index.html");
            return readAll(in);
        } catch (Exception e) { return ""; }
    }

    private static String readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384]; int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Downloads the newest app page. Reports to the page through window.__updateResult(status). */
    private void checkForUpdate(final boolean manual) {
        new Thread(() -> {
            String status;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(UPDATE_URL + "?t=" + System.currentTimeMillis()).openConnection();
                c.setConnectTimeout(10000); c.setReadTimeout(20000);
                c.setRequestProperty("Cache-Control", "no-cache");
                int code = c.getResponseCode();
                if (code != 200) {
                    status = code == 404 ? "unreachable" : "error";
                } else {
                    String html = readAll(c.getInputStream());
                    if (html.length() < 20000 || !html.contains(MARKER) || !html.contains("</html>")) {
                        status = "invalid";
                    } else if (html.equals(currentHtml())) {
                        status = "current";
                    } else {
                        File dir = updatedFile().getParentFile();
                        if (!dir.exists()) dir.mkdirs();
                        File tmp = new File(dir, "index.html.tmp");
                        try (OutputStream o = new FileOutputStream(tmp)) { o.write(html.getBytes(StandardCharsets.UTF_8)); }
                        if (!tmp.renameTo(updatedFile())) throw new java.io.IOException("rename failed");
                        status = "updated";
                    }
                }
            } catch (Exception e) {
                status = "offline";
            }
            final String st = status;
            runOnUiThread(() -> web.evaluateJavascript(
                    "window.__updateResult && window.__updateResult('" + st + "'," + manual + ")", null));
        }).start();
    }

    /** Called from the page as window.AndroidBridge.saveText(name, text) to save a backup file. */
    private class Bridge {
        @JavascriptInterface
        public void checkUpdate() { checkForUpdate(true); }

        @JavascriptInterface
        public void resetUpdate() {
            File f = updatedFile();
            if (f.exists()) f.delete();
            runOnUiThread(() -> web.reload());
        }

        @JavascriptInterface
        public boolean hasUpdate() { return updatedFile().exists(); }

        @JavascriptInterface
        public void saveText(final String fileName, final String text) {
            runOnUiThread(() -> {
                pendingSaveText = text;
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/json");
                intent.putExtra(Intent.EXTRA_TITLE, fileName);
                try {
                    startActivityForResult(intent, REQ_SAVE);
                } catch (ActivityNotFoundException e) {
                    Toast.makeText(MainActivity.this, "No app available to save files", Toast.LENGTH_LONG).show();
                }
            });
        }

        /** Lets the user create or pick the Drive file that holds Close Read's data. */
        @JavascriptInterface
        public void linkDrive(final boolean create) {
            runOnUiThread(() -> {
                Intent intent = new Intent(create ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType(create ? "application/json" : "*/*");
                if (create) intent.putExtra(Intent.EXTRA_TITLE, "close-read-data.json");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try {
                    startActivityForResult(intent, REQ_LINK);
                } catch (ActivityNotFoundException e) {
                    Toast.makeText(MainActivity.this, "No file picker available", Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void unlinkDrive() {
            String u = prefs.getString(PREF_SYNC_URI, null);
            if (u != null) {
                try {
                    getContentResolver().releasePersistableUriPermission(Uri.parse(u),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception ignored) { }
            }
            prefs.edit().remove(PREF_SYNC_URI).remove(PREF_SYNC_NAME).apply();
        }

        @JavascriptInterface
        public String syncInfo() {
            String u = prefs.getString(PREF_SYNC_URI, null);
            String name = prefs.getString(PREF_SYNC_NAME, "");
            return "{\"linked\":" + (u != null) + ",\"name\":" + jsonString(name) + "}";
        }

        @JavascriptInterface
        public String readSync() {
            String u = prefs.getString(PREF_SYNC_URI, null);
            if (u == null) return "";
            try (InputStream in = getContentResolver().openInputStream(Uri.parse(u))) {
                if (in == null) return "";
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
                return buf.toString("UTF-8");
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String writeSync(String text) {
            String u = prefs.getString(PREF_SYNC_URI, null);
            if (u == null) return "unlinked";
            try (OutputStream out = getContentResolver().openOutputStream(Uri.parse(u), "wt")) {
                if (out == null) return "error";
                out.write(text.getBytes(StandardCharsets.UTF_8));
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }
    }

    private static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return "close-read-data.json";
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK) {
            if (fileCallback == null) return;
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
            fileCallback.onReceiveValue(result);
            fileCallback = null;
        } else if (requestCode == REQ_LINK) {
            boolean ok = false;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception ignored) { }
                prefs.edit().putString(PREF_SYNC_URI, uri.toString()).putString(PREF_SYNC_NAME, displayName(uri)).apply();
                ok = true;
            }
            web.evaluateJavascript("window.__driveLinked && window.__driveLinked(" + ok + ")", null);
        } else if (requestCode == REQ_SAVE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null && pendingSaveText != null) {
                try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
                    if (out != null) out.write(pendingSaveText.getBytes(StandardCharsets.UTF_8));
                    Toast.makeText(this, "Backup saved", Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(this, "Couldn't save the backup", Toast.LENGTH_LONG).show();
                }
            }
            pendingSaveText = null;
        }
    }

    @Override
    public void onBackPressed() {
        // Let the page close sheets / go back to home first.
        web.evaluateJavascript("(window.__back && window.__back()) ? 'yes' : 'no'", value -> {
            if (value == null || !value.contains("yes")) finish();
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        web.saveState(outState);
    }
}
