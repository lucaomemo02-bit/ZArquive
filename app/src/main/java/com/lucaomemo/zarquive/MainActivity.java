package com.lucaomemo.zarquive;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Locale;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final int REQ_FILES = 7;
    private static final String SITE = "lucaomemo02-bit.github.io";
    private WebView web;
    private ValueCallback<Uri[]> chooser;
    private NotificationManager nm;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF000000);
        getWindow().setNavigationBarColor(0xFF000000);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("zq", "Progresso", NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel("zqerr", "Erros", NotificationManager.IMPORTANCE_HIGH));
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "AB");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (chooser != null) chooser.onReceiveValue(null);
                chooser = cb;
                try {
                    startActivityForResult(p.createIntent(), REQ_FILES);
                } catch (Exception e) {
                    chooser = null;
                    return false;
                }
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("file".equals(u.getScheme()) || SITE.equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { }
                return true;
            }
            @Override
            public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                if (req.isForMainFrame()) v.loadUrl("file:///android_asset/index.html");
            }
            @Override
            public void onPageFinished(WebView v, String url) {
                if (getIntent().getIntExtra("console", 0) == 1) v.evaluateJavascript("if(window.openConsole)openConsole()", null);
            }
        });
        web.loadUrl("https://" + SITE + "/ZArquive/");
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_FILES && chooser != null) {
            chooser.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            chooser = null;
        } else {
            super.onActivityResult(req, res, data);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent.getIntExtra("console", 0) == 1) web.evaluateJavascript("if(window.openConsole)openConsole()", null);
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("(function(){var c=document.getElementById('con');if(c&&c.classList.contains('on')){closeCon();return 1}var m=document.getElementById('m');if(m&&m.classList.contains('on')){closeM();return 1}return 0})()",
            v -> { if (!"1".equals(v)) finish(); });
    }

    private void js(String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    private Uri saveToDownloads(String name, byte[] d) throws Exception {
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (ext.equals("jar")) mime = "application/java-archive";
        if (ext.equals("apk")) mime = "application/vnd.android.package-archive";
        if (mime == null) mime = "application/octet-stream";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        v.put(MediaStore.Downloads.MIME_TYPE, mime);
        v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ZArquive");
        Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        try (OutputStream o = getContentResolver().openOutputStream(u)) { o.write(d); }
        return u;
    }

    private class Bridge {
        @JavascriptInterface
        public void progress(String label, int pct, boolean done) {
            Notification.Builder n = new Notification.Builder(MainActivity.this, "zq")
                .setContentTitle("ZArquive")
                .setContentText(label + (pct >= 0 && !done ? "  " + pct + "%" : ""))
                .setOnlyAlertOnce(true)
                .setOngoing(!done)
                .setSmallIcon(done ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_sys_download);
            if (done) n.setProgress(0, 0, false); else n.setProgress(100, Math.max(pct, 0), pct < 0);
            nm.notify(1, n.build());
        }

        @JavascriptInterface
        public void clear() { nm.cancel(1); }

        @JavascriptInterface
        public void error(String msg) {
            Intent i = new Intent(MainActivity.this, MainActivity.class);
            i.putExtra("console", 1);
            i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(MainActivity.this, 2, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder n = new Notification.Builder(MainActivity.this, "zqerr")
                .setContentTitle("ZArquive: erro")
                .setContentText(msg)
                .setStyle(new Notification.BigTextStyle().bigText(msg))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
                .setContentIntent(pi);
            nm.notify(2, n.build());
        }

        @JavascriptInterface
        public void save(String name, String b64) {
            try {
                saveToDownloads(name, Base64.decode(b64, Base64.DEFAULT));
                toast("Salvo em Downloads/ZArquive");
            } catch (Exception e) {
                toast("Erro ao salvar: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public void install(String name) {
            try {
                File f = new File(new File(getFilesDir(), "out"), name);
                byte[] d = new byte[(int) f.length()];
                try (FileInputStream in = new FileInputStream(f)) {
                    int off = 0, n;
                    while (off < d.length && (n = in.read(d, off, d.length - off)) > 0) off += n;
                }
                Uri u = saveToDownloads(name, d);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(u, "application/vnd.android.package-archive");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception e) {
                toast("Não consegui abrir o instalador: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public String readResult(String name) {
            try {
                File f = new File(new File(getFilesDir(), "out"), name);
                byte[] d = new byte[(int) f.length()];
                try (FileInputStream in = new FileInputStream(f)) {
                    int off = 0, n;
                    while (off < d.length && (n = in.read(d, off, d.length - off)) > 0) off += n;
                }
                return Base64.encodeToString(d, Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void compile(String optsJson, String zipB64) {
            Runnable job = () -> {
                boolean ok = false;
                String res = "";
                try {
                    JSONObject o = new JSONObject(optsJson);
                    byte[] zip = Base64.decode(zipB64, Base64.DEFAULT);
                    Toolchain t = new Toolchain(MainActivity.this, new Toolchain.Out() {
                        public void log(String s, boolean err) { js("window.zqLog&&zqLog(" + JSONObject.quote(s) + "," + err + ")"); }
                        public void progress(String label, int pct) { js("window.zqProg&&zqProg(" + JSONObject.quote(label) + "," + pct + ")"); }
                    });
                    res = t.run(o, zip).getName();
                    ok = true;
                } catch (Throwable t) {
                    StringWriter sw = new StringWriter();
                    t.printStackTrace(new PrintWriter(sw));
                    js("window.zqLog&&zqLog(" + JSONObject.quote("ERRO: " + t + "\n" + sw) + ",true)");
                }
                js("window.zqDone&&zqDone(" + ok + "," + JSONObject.quote(res) + ")");
            };
            new Thread(null, job, "zq-build", 128L * 1024 * 1024).start();
        }

        private void toast(String t) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, t, Toast.LENGTH_LONG).show());
        }
    }
}
