package app.closeread;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.provider.OpenableColumns;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONObject;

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
    private FrameLayout root;
    private WebViewAssetLoader loader;
    /** Second WebView for live articles (Substack, magazines), shown over the app. */
    private WebView article;
    private String articleOverlay = "";   // the overlay script, sent by the page (so it updates with index.html)
    private String articlePayload = "{}"; // article details, highlights, reading settings
    private String articleStartUrl = null;
    private ValueCallback<Uri[]> fileCallback;
    private String pendingSaveText;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("closeread", MODE_PRIVATE);
        web = new WebView(this);
        web.setBackgroundColor(0xFFFFFFFF);
        root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        CookieManager.getInstance().setAcceptCookie(true);

        loader = new WebViewAssetLoader.Builder()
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

    /* ---------- Article viewer ---------- */

    private void showArticle(String json) {
        try {
            JSONObject p = new JSONObject(json);
            String url = p.optString("url", "");
            if (!url.startsWith("http")) return;
            if (p.has("overlay")) { articleOverlay = p.optString("overlay", ""); p.remove("overlay"); }
            articlePayload = p.toString();
            articleStartUrl = url;
            if (article == null) createArticleView();
            article.setVisibility(View.VISIBLE);
            article.bringToFront();
            article.loadUrl(url);
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't open that article", Toast.LENGTH_SHORT).show();
        }
    }

    private void createArticleView() {
        article = new WebView(this);
        article.setBackgroundColor(0xFFFFFFFF);
        WebSettings s = article.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportMultipleWindows(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setAllowFileAccess(false);
        s.setTextZoom(100);
        // keeps paid-Substack and magazine sign-ins between visits
        CookieManager.getInstance().setAcceptThirdPartyCookies(article, true);
        article.addJavascriptInterface(new ArticleBridge(), "CloseReadWeb");
        article.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                // lets the reader view use the app's bundled fonts (e.g. Palatino's stand-in, Pagella)
                if (HOST.equals(request.getUrl().getHost())) {
                    WebResourceResponse r = loader.shouldInterceptRequest(request.getUrl());
                    if (r != null) {
                        java.util.Map<String, String> h = new java.util.HashMap<>();
                        h.put("Access-Control-Allow-Origin", "*");
                        r.setResponseHeaders(h);
                    }
                    return r;
                }
                return null;
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) { inject(view, url); }

            @Override
            public void onPageFinished(WebView view, String url) { inject(view, url); }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl())); } catch (Exception ignored) { }
                return true;
            }
        });
        article.setWebChromeClient(new WebChromeClient());
        root.addView(article, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void inject(WebView view, String url) {
        if (url == null || !url.startsWith("http") || articleOverlay.isEmpty()) return;
        view.evaluateJavascript(articleOverlay + "\n;window.__CR_INIT && window.__CR_INIT(" + articlePayload + ");", null);
    }

    private boolean articleOpen() { return article != null && article.getVisibility() == View.VISIBLE; }

    private void hideArticle(boolean finished) {
        if (!articleOpen()) return;
        article.setVisibility(View.GONE);
        article.stopLoading();
        article.loadUrl("about:blank");
        article.clearHistory();
        articleStartUrl = null;
        CookieManager.getInstance().flush();
        web.evaluateJavascript("window.__fromArticle && window.__fromArticle(" + jsonString("{\"type\":\"" + (finished ? "finished" : "closed") + "\"}") + ")", null);
    }

    /** Messages from the overlay on the article page. Data only; nothing here acts on the phone. */
    private class ArticleBridge {
        @JavascriptInterface
        public void post(final String json) {
            if (json == null || json.length() > 20000) return;
            runOnUiThread(() -> web.evaluateJavascript("window.__fromArticle && window.__fromArticle(" + jsonString(json) + ")", null));
        }

        @JavascriptInterface
        public void close() { runOnUiThread(() -> hideArticle(false)); }

        @JavascriptInterface
        public void finish() { runOnUiThread(() -> hideArticle(true)); }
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
        public void openArticle(final String json) { runOnUiThread(() -> showArticle(json)); }

        /** Reads a Substack feed from the phone (Substack refuses GitHub's servers). Only https://<name>.substack.com/feed is allowed. */
        @JavascriptInterface
        public void fetchFeed(final String url, final String id) {
            new Thread(() -> {
                boolean ok = false;
                String text;
                try {
                    Uri u = Uri.parse(url);
                    String host = u.getHost() == null ? "" : u.getHost().toLowerCase();
                    if (!"https".equals(u.getScheme()) || !host.endsWith(".substack.com") || !"/feed".equals(u.getPath()))
                        throw new IllegalArgumentException("not a Substack feed");
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(20000);
                    c.setRequestProperty("User-Agent", "CloseRead/1.0 (Android; personal feed reader)");
                    c.setRequestProperty("Accept", "application/rss+xml, application/xml;q=0.9, */*;q=0.5");
                    int code = c.getResponseCode();
                    if (code != 200) throw new Exception("HTTP " + code);
                    InputStream in = c.getInputStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n, total = 0;
                    while ((n = in.read(buf)) > 0 && total < 6_000_000) { out.write(buf, 0, n); total += n; }
                    in.close();
                    c.disconnect();
                    // full post bodies aren't needed (the article opens on the site), so drop them before handing the feed to the page
                    text = out.toString("UTF-8").replaceAll("(?s)<content:encoded>.*?</content:encoded>", "");
                    ok = true;
                } catch (Exception e) {
                    text = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                }
                final String js = "window.__feedResult && window.__feedResult(" + jsonString(id) + "," + ok + "," + jsonString(text) + ")";
                runOnUiThread(() -> web.evaluateJavascript(js, null));
            }).start();
        }

        /** Latest highlights and settings, used when the article page reloads (e.g. after signing in). */
        @JavascriptInterface
        public void updateArticle(final String json) {
            runOnUiThread(() -> {
                try { JSONObject p = new JSONObject(json); p.remove("overlay"); articlePayload = p.toString(); } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface
        public void openExternal(final String url) {
            runOnUiThread(() -> { try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { } });
        }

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
        if (articleOpen()) {
            // close the note panel first, then step back through links, then return to the app
            article.evaluateJavascript("window.__CR_BACK ? window.__CR_BACK() : 'no'", value -> {
                if (value != null && value.contains("yes")) return;
                String cur = article.getUrl();
                if (article.canGoBack() && cur != null && articleStartUrl != null && !cur.equals(articleStartUrl)) article.goBack();
                else hideArticle(false);
            });
            return;
        }
        // Let the page close sheets / go back to home first.
        web.evaluateJavascript("(window.__back && window.__back()) ? 'yes' : 'no'", value -> {
            if (value == null || !value.contains("yes")) finish();
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
        if (articleOpen()) article.evaluateJavascript("window.__CR_SAVE && window.__CR_SAVE()", null);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        web.saveState(outState);
    }
}
