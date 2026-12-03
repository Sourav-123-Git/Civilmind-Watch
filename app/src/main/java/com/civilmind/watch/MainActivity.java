package com.civilmind.watch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.util.Base64;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {
    static final String HOST = "127.0.0.1";
    static final int PORT = 38417;
    static final String TOKEN = java.util.UUID.randomUUID().toString();
    static LocalServer SERVER;      // one server for the whole app process, reused by every activity instance
    static final int REQ_TREE = 11, REQ_FILE = 12;

    WebView web;
    ValueCallback<Uri[]> fileCb;
    String pendingPickId;
    boolean hadAccess;
    AlertDialog accessDialog;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        web.setBackgroundColor(0xFF0F1115);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return !(HOST.equals(r.getUrl().getHost()) && r.getUrl().getPort() == PORT);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                String[] acc = p.getAcceptTypes();
                String type = (acc != null && acc.length > 0 && acc[0] != null && !acc[0].isEmpty()) ? acc[0].split(",")[0].trim() : "*/*";
                if (type.startsWith(".")) type = "*/*";
                i.setType(type);
                if (p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { startActivityForResult(i, REQ_FILE); } catch (Exception e) { fileCb = null; return false; }
                return true;
            }
        });

        hadAccess = hasAccess();
        startServer();
        web.loadUrl("http://" + HOST + ":" + PORT + "/index.html");
        if (!hadAccess) askAccess();
    }

    synchronized void startServer() {
        if (SERVER != null && SERVER.isAlive()) return;
        String err = "";
        for (int i = 0; i < 5; i++) {
            try {
                final android.content.res.AssetManager am = getApplicationContext().getAssets();
                SERVER = new LocalServer(PORT, TOKEN, name -> am.open(name));
                SERVER.start();
                return;
            } catch (IOException e) {
                err = String.valueOf(e.getMessage());
                try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            }
        }
        Toast.makeText(this, "Cannot start video server: " + err, Toast.LENGTH_LONG).show();
    }

    // ── All files access ────────────────────────────────────────────────────
    boolean hasAccess() { return Environment.isExternalStorageManager(); }

    void askAccess() {
        if (accessDialog != null && accessDialog.isShowing()) return;
        accessDialog = new AlertDialog.Builder(this)
            .setTitle("Allow file access")
            .setMessage("CivilMind-Watch needs \"All files access\" to read your videos and save screenshots and progress. "
                + "It is granted once and kept, so you never have to reconnect.\n\nOn the next screen, turn the switch ON, then come back.")
            .setPositiveButton("Open settings", (d, w) -> openAccessSettings())
            .setNegativeButton("Later", null)
            .show();
    }

    void openAccessSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); }
            catch (Exception ignored) { }
        }
    }

    // ── Lifecycle: keep the same state when switching apps ─────────────────
    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) web.evaluateJavascript("window.__appHidden && window.__appHidden()", null);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web == null) return;
        if (!hadAccess && hasAccess()) { hadAccess = true; web.reload(); return; }
        web.evaluateJavascript("window.__appShown && window.__appShown()", null);
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.__back ? window.__back() : false", v -> {
            if (!"true".equals(v)) moveTaskToBack(true);   // keep the app alive instead of closing it
        });
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_TREE) {
            String path = null;
            if (res == RESULT_OK && data != null && data.getData() != null) {
                path = treeToPath(data.getData());
                if (path == null) Toast.makeText(this, "Please pick a folder on the phone's storage", Toast.LENGTH_LONG).show();
            }
            String js = "window.AndroidFS && AndroidFS._done(" + JSONObject.quote(pendingPickId == null ? "" : pendingPickId)
                + "," + (path == null ? "null" : JSONObject.quote(path)) + ")";
            pendingPickId = null;
            web.evaluateJavascript(js, null);
        } else if (req == REQ_FILE) {
            if (fileCb == null) return;
            Uri[] out = null;
            if (res == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null) {
                    out = new Uri[clip.getItemCount()];
                    for (int i = 0; i < clip.getItemCount(); i++) out[i] = clip.getItemAt(i).getUri();
                } else if (data.getData() != null) out = new Uri[]{ data.getData() };
            }
            fileCb.onReceiveValue(out);
            fileCb = null;
        }
    }

    // Folder picker result (content URI) -> real path
    String treeToPath(Uri uri) {
        try {
            String id = DocumentsContract.getTreeDocumentId(uri);
            if (id.startsWith("raw:")) return id.substring(4);
            int c = id.indexOf(':');
            String vol = c >= 0 ? id.substring(0, c) : id;
            String rel = c >= 0 ? id.substring(c + 1) : "";
            File base;
            if ("primary".equalsIgnoreCase(vol)) base = Environment.getExternalStorageDirectory();
            else if ("home".equalsIgnoreCase(vol)) base = new File(Environment.getExternalStorageDirectory(), "Documents");
            else base = new File("/storage/" + vol);
            File f = rel.isEmpty() ? base : new File(base, rel);
            return f.isDirectory() ? f.getAbsolutePath() : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ── Bridge used by the page ─────────────────────────────────────────────
    class Bridge {
        @JavascriptInterface public String token() { return TOKEN; }
        @JavascriptInterface public boolean hasAccess() { return MainActivity.this.hasAccess(); }
        @JavascriptInterface public void requestAccess() { runOnUiThread(MainActivity.this::askAccess); }

        @JavascriptInterface public void pickFolder(String id) {
            runOnUiThread(() -> {
                pendingPickId = id;
                try { startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_TREE); }
                catch (Exception e) {
                    web.evaluateJavascript("window.AndroidFS && AndroidFS._done(" + JSONObject.quote(id) + ",null)", null);
                }
            });
        }

        @JavascriptInterface public String list(String path) {
            JSONArray out = new JSONArray();
            File[] fs = new File(path).listFiles();
            if (fs != null) {
                Arrays.sort(fs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
                for (File f : fs) {
                    if (f.getName().startsWith(".")) continue;
                    JSONArray e = new JSONArray();
                    e.put(f.getName()); e.put(f.isDirectory());
                    out.put(e);
                }
            }
            return out.toString();
        }

        @JavascriptInterface public boolean exists(String path) { return new File(path).exists(); }
        @JavascriptInterface public boolean isDir(String path) { return new File(path).isDirectory(); }
        @JavascriptInterface public boolean mkdir(String path) { File f = new File(path); return f.isDirectory() || f.mkdirs(); }

        @JavascriptInterface public String readText(String path) {
            File f = new File(path);
            if (!f.isFile()) return null;
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[(int) f.length()];
                int off = 0, n;
                while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
                return new String(buf, 0, off, StandardCharsets.UTF_8);
            } catch (IOException e) { return null; }
        }

        @JavascriptInterface public boolean writeText(String path, String text) {
            return write(new File(path), text.getBytes(StandardCharsets.UTF_8));
        }

        @JavascriptInterface public boolean writeBase64(String path, String b64) {
            try { return write(new File(path), Base64.decode(b64, Base64.DEFAULT)); }
            catch (Exception e) { return false; }
        }

        @JavascriptInterface public String saveDownload(String name, String text) {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CivilMind-Watch");
            dir.mkdirs();
            File f = new File(dir, name);
            return write(f, text.getBytes(StandardCharsets.UTF_8)) ? f.getAbsolutePath() : null;
        }

        @JavascriptInterface public void setImmersive(boolean on) {
            runOnUiThread(() -> {
                WindowInsetsController c = getWindow().getInsetsController();
                if (c == null) return;
                if (on) {
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    c.hide(WindowInsets.Type.systemBars());
                } else c.show(WindowInsets.Type.systemBars());
            });
        }

        @JavascriptInterface public void keepScreenOn(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }
    }

    // Write via a temp file, then rename, so a cut-off save never corrupts the old file
    static boolean write(File f, byte[] data) {
        try {
            File parent = f.getParentFile();
            if (parent != null) parent.mkdirs();
            File tmp = new File(parent, f.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(data); out.getFD().sync(); }
            if (f.exists() && !f.delete()) return false;
            return tmp.renameTo(f);
        } catch (IOException e) { return false; }
    }
}
