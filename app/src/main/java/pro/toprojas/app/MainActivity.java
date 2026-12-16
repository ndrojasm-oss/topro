package pro.toprojas.app;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;

/**
 * TOPRojas · contenedor Android del HTML.
 * - Sirve el HTML desde https://appassets.androidplatform.net (origen seguro: GPS y almacenamiento local).
 * - GPS: pide permiso de ubicación precisa y lo concede a la página.
 * - Descargas (imágenes, CSV…) → carpeta Descargas del teléfono.
 * - Imprimir / guardar como PDF con el servicio de impresión de Android.
 * - Ventanas de informe (window.open) en una capa con botones Cerrar e Imprimir / PDF.
 * - Botón atrás del teléfono = "← Volver" de la app.
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + HOST + "/assets/index.html";
    private static final int REQ_LOCATION = 41;
    private static final int REQ_FILE = 42;

    private FrameLayout root;
    private WebView main;
    private final ArrayList<View> popups = new ArrayList<>();
    private final ArrayList<WebView> popupViews = new ArrayList<>();
    private WebViewAssetLoader assetLoader;

    private GeolocationPermissions.Callback pendingGeoCallback;
    private String pendingGeoOrigin;
    private ValueCallback<Uri[]> fileCallback;
    private long lastBack = 0;

    /* Script que se inyecta en todas las páginas y marcos (iframes). */
    private static final String BRIDGE_JS =
        "(function(){if(window.__tpApk)return;window.__tpApk=1;" +
        "var B=window.AndroidBridge;if(!B)return;" +
        "var rv=URL.revokeObjectURL.bind(URL);URL.revokeObjectURL=function(u){setTimeout(function(){rv(u)},60000)};" +
        "function save(href,name){name=name||'TOPRojas';" +
        " if(/^data:/i.test(href)){var m=href.match(/^data:([^;,]*)(;[^,]*)?,([\\s\\S]*)$/);if(!m)return false;" +
        "  var mime=m[1]||'application/octet-stream',b64=(m[2]&&/base64/i.test(m[2]))?m[3]:btoa(unescape(encodeURIComponent(decodeURIComponent(m[3]))));" +
        "  B.saveFile(name,mime,b64);return true}" +
        " if(/^blob:/i.test(href)){fetch(href).then(function(r){return r.blob()}).then(function(b){var fr=new FileReader();" +
        "  fr.onload=function(){var s=String(fr.result);B.saveFile(name,b.type||'application/octet-stream',s.slice(s.indexOf(',')+1))};fr.readAsDataURL(b)})" +
        "  .catch(function(e){B.toast('No se pudo guardar: '+e)});return true}" +
        " return false}" +
        "var oc=HTMLAnchorElement.prototype.click;HTMLAnchorElement.prototype.click=function(){" +
        " if(this.hasAttribute('download')&&save(this.href,this.getAttribute('download')))return;return oc.apply(this,arguments)};" +
        "document.addEventListener('click',function(e){var a=e.target&&e.target.closest&&e.target.closest('a[download]');" +
        " if(a&&save(a.href,a.getAttribute('download'))){e.preventDefault();e.stopPropagation()}},true);" +
        "window.print=function(){B.print(document.title||'TOPRojas')};" +
        "var oo=window.open;window.open=function(){var w=oo.apply(window,arguments);" +
        " try{if(w){w.print=function(){B.printPopup()}}}catch(e){}return w};" +
        "})();";

    /* Botón atrás: usa la navegación propia de la app. Devuelve 'y' si la app lo gestionó. */
    private static final String BACK_JS =
        "(function(){try{var a=document.querySelector('.module.active');" +
        "if(a&&a.id!=='mod-inicio'&&window.navBack){navBack();return 'y'}" +
        "var i=document.getElementById('mod-inicio');" +
        "if(i&&i.classList.contains('showMods')&&window.homeView){homeView('hero');return 'y'}" +
        "}catch(e){}return 'n'})()";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WebView.setWebContentsDebuggingEnabled(true);

        assetLoader = new WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
            .build();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#11161A"));
        main = createWebView();
        root.addView(main, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        if (savedInstanceState != null) {
            main.restoreState(savedInstanceState);
        } else {
            main.loadUrl(START_URL);
        }
        askLocationPermission();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (main != null) main.saveState(outState);
    }

    /* ---------- WebView ---------- */

    private WebView createWebView() {
        WebView w = new WebView(this);
        w.setBackgroundColor(Color.parseColor("#11161A"));
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setTextZoom(100);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        w.addJavascriptInterface(new Bridge(w), "AndroidBridge");
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(w, BRIDGE_JS, Collections.singleton("*"));
            } catch (Exception ignored) { }
        }
        w.setWebViewClient(new Client());
        w.setWebChromeClient(new Chrome());
        return w;
    }

    private class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            return assetLoader.shouldInterceptRequest(request.getUrl());
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            String scheme = u.getScheme() == null ? "" : u.getScheme();
            if (HOST.equals(u.getHost()) || "about".equals(scheme) || "blob".equals(scheme) || "data".equals(scheme)) {
                return false;
            }
            if (request.isForMainFrame() && ("http".equals(scheme) || "https".equals(scheme)
                    || "mailto".equals(scheme) || "tel".equals(scheme) || "geo".equals(scheme))) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception e) {
                    toast("No se pudo abrir el enlace");
                }
                return true;
            }
            return false;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            view.evaluateJavascript(BRIDGE_JS, null);
        }
    }

    private class Chrome extends WebChromeClient {
        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
            if (hasLocationPermission()) {
                callback.invoke(origin, true, false);
            } else {
                pendingGeoOrigin = origin;
                pendingGeoCallback = callback;
                askLocationPermission();
            }
        }

        @Override
        public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            try {
                Intent i = params.createIntent();
                i.addCategory(Intent.CATEGORY_OPENABLE);
                if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                startActivityForResult(Intent.createChooser(i, "Elegir archivo"), REQ_FILE);
                return true;
            } catch (Exception e) {
                fileCallback = null;
                toast("No se pudo abrir el selector de archivos");
                return false;
            }
        }

        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
            WebView pop = createWebView();
            showPopup(pop);
            WebView.WebViewTransport t = (WebView.WebViewTransport) resultMsg.obj;
            t.setWebView(pop);
            resultMsg.sendToTarget();
            return true;
        }

        @Override
        public void onCloseWindow(WebView window) {
            closePopup(window);
        }
    }

    /* ---------- Ventanas de informe ---------- */

    private void showPopup(final WebView pop) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.parseColor("#11161A"));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#1B2026"));
        int pad = dp(8);
        bar.setPadding(pad, pad, pad, pad);

        Button close = new Button(this);
        close.setText("← Cerrar");
        close.setAllCaps(false);
        close.setOnClickListener(v -> closePopup(pop));

        TextView title = new TextView(this);
        title.setText("Informe");
        title.setTextColor(Color.parseColor("#ECE8DF"));
        title.setTextSize(16);
        title.setPadding(dp(12), 0, dp(12), 0);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);

        Button print = new Button(this);
        print.setText("Imprimir / PDF");
        print.setAllCaps(false);
        print.setBackgroundColor(Color.parseColor("#F5B000"));
        print.setTextColor(Color.parseColor("#16191C"));
        print.setOnClickListener(v -> printWebView(pop, "TOPRojas informe"));

        bar.addView(close);
        bar.addView(title, tl);
        bar.addView(print);

        box.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(pop, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        popups.add(box);
        popupViews.add(pop);
    }

    private void closePopup(WebView pop) {
        int i = popupViews.indexOf(pop);
        if (i < 0) return;
        View box = popups.remove(i);
        popupViews.remove(i);
        root.removeView(box);
        try { pop.destroy(); } catch (Exception ignored) { }
    }

    /* ---------- Imprimir / PDF ---------- */

    private void printWebView(WebView w, String name) {
        try {
            PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
            PrintDocumentAdapter adapter = w.createPrintDocumentAdapter(name);
            pm.print(name, adapter, new PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize.ISO_A4).build());
        } catch (Exception e) {
            toast("No se pudo imprimir: " + e.getMessage());
        }
    }

    /* ---------- Puente JavaScript ---------- */

    private class Bridge {
        private final WebView owner;
        Bridge(WebView owner) { this.owner = owner; }

        @JavascriptInterface
        public void print(final String title) {
            runOnUiThread(() -> printWebView(owner, safeName(title)));
        }

        @JavascriptInterface
        public void printPopup() {
            runOnUiThread(() -> {
                WebView target = popupViews.isEmpty() ? owner : popupViews.get(popupViews.size() - 1);
                printWebView(target, "TOPRojas informe");
            });
        }

        @JavascriptInterface
        public void toast(final String msg) {
            runOnUiThread(() -> MainActivity.this.toast(msg));
        }

        @JavascriptInterface
        public void saveFile(final String name, final String mime, final String base64) {
            try {
                byte[] data = Base64.decode(base64, Base64.DEFAULT);
                final String where = writeDownload(safeName(name), mime, data);
                runOnUiThread(() -> MainActivity.this.toast("Guardado en " + where));
            } catch (Exception e) {
                runOnUiThread(() -> MainActivity.this.toast("No se pudo guardar: " + e.getMessage()));
            }
        }
    }

    private String writeDownload(String name, String mime, byte[] data) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TOPRojas");
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("sin acceso a Descargas");
            try (OutputStream os = cr.openOutputStream(uri)) {
                if (os == null) throw new Exception("sin acceso a Descargas");
                os.write(data);
            }
            return "Descargas/TOPRojas/" + name;
        } else {
            File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) dir = getFilesDir();
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, name);
            try (FileOutputStream os = new FileOutputStream(f)) {
                os.write(data);
            }
            return f.getAbsolutePath();
        }
    }

    private static String safeName(String n) {
        if (n == null || n.trim().isEmpty()) n = "TOPRojas";
        n = n.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (n.length() > 120) n = n.substring(0, 120);
        return n;
    }

    /* ---------- GPS ---------- */

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void askLocationPermission() {
        if (!hasLocationPermission()) {
            requestPermissions(new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOCATION) {
            boolean ok = hasLocationPermission();
            if (pendingGeoCallback != null) {
                pendingGeoCallback.invoke(pendingGeoOrigin, ok, false);
                pendingGeoCallback = null;
                pendingGeoOrigin = null;
            }
            if (!ok) toast("Sin permiso de ubicación el GPS no funcionará. Puedes activarlo en Ajustes › Apps › TOPRojas › Permisos.");
        }
    }

    /* ---------- Selector de archivos ---------- */

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && fileCallback != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    result = new Uri[n];
                    for (int i = 0; i < n; i++) result[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(result);
            fileCallback = null;
        }
    }

    /* ---------- Botón atrás ---------- */

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (!popupViews.isEmpty()) {
            closePopup(popupViews.get(popupViews.size() - 1));
            return;
        }
        main.evaluateJavascript(BACK_JS, value -> {
            if (value != null && value.contains("y")) return;
            long now = System.currentTimeMillis();
            if (now - lastBack < 2000) {
                finish();
            } else {
                lastBack = now;
                toast("Pulsa atrás otra vez para salir");
            }
        });
    }

    /* ---------- Utilidades ---------- */

    private void toast(String m) {
        Toast.makeText(this, m, Toast.LENGTH_LONG).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        for (WebView p : new ArrayList<>(popupViews)) closePopup(p);
        if (main != null) main.destroy();
        super.onDestroy();
    }
}
