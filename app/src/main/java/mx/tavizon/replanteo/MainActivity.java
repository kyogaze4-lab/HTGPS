package mx.tavizon.replanteo;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.GnssMeasurementRequest;
import android.location.GnssMeasurementsEvent;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.view.WindowManager;
import android.webkit.GeolocationPermissions;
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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_LOCATION = 10;
    private static final int REQ_OPEN_FILE = 11;
    private static final int REQ_SAVE_FILE = 12;
    private static final String START_URL = "https://appassets.androidplatform.net/assets/www/index.html";

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private String pendingGeoOrigin;
    private GeolocationPermissions.Callback pendingGeoCallback;
    private String pendingSaveText;

    // GPS nativo: lecturas directas del receptor, sin pasar por el navegador
    private LocationManager lm;
    private boolean gpsWanted = false;
    private boolean gpsRunning = false;
    private long lastGpsFix = 0;

    private final LocationListener gpsListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location l) {
            boolean isMain = primaryProvider.equals(l.getProvider());
            if (isMain) lastGpsFix = System.currentTimeMillis();
            else if (System.currentTimeMillis() - lastGpsFix < 5000) return; // con el proveedor principal activo se ignora la red
            // Ubicación simulada = viene de un receptor GNSS externo (Bluetooth/RTK) a través de su app
            boolean mock = Build.VERSION.SDK_INT >= 31 ? l.isMock() : l.isFromMockProvider();
            String js = String.format(Locale.US,
                    "window.__nativeFix&&__nativeFix(%.9f,%.9f,%.3f,%.1f,%.2f,%d,%d,'%s')",
                    l.getLatitude(), l.getLongitude(),
                    l.hasAccuracy() ? l.getAccuracy() : 99.0,
                    l.hasBearing() ? l.getBearing() : -1.0,
                    l.hasSpeed() ? l.getSpeed() : -1.0,
                    l.getTime(), mock ? 1 : 0, l.getProvider());
            if (web != null) web.evaluateJavascript(js, null);
        }
        @Override public void onStatusChanged(String p, int s, Bundle b) { }
        @Override public void onProviderEnabled(String p) { }
        @Override public void onProviderDisabled(String p) {
            if (LocationManager.GPS_PROVIDER.equals(p)) jsError("La ubicación del teléfono está apagada. Actívala en Ajustes.");
        }
    };

    /*
     * Satélites: cuenta señales y satélites distintos (un satélite de doble frecuencia
     * aparece dos veces, una en L1 y otra en L5), y los separa por constelación:
     * 0 otros, 1 GPS, 2 SBAS, 3 GLONASS, 4 QZSS, 5 BeiDou, 6 Galileo, 7 NavIC.
     */
    private final GnssStatus.Callback gnssCallback = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus status) {
            int used = 0, total = status.getSatelliteCount();
            int[] vC = new int[8], uC = new int[8], l5 = new int[8];
            java.util.HashSet<Integer> satV = new java.util.HashSet<>(), satU = new java.util.HashSet<>();
            java.util.HashSet<Integer> satVc[] = new java.util.HashSet[8], satUc[] = new java.util.HashSet[8];
            for (int k = 0; k < 8; k++) { satVc[k] = new java.util.HashSet<>(); satUc[k] = new java.util.HashSet<>(); }
            for (int i = 0; i < total; i++) {
                int c = status.getConstellationType(i);
                if (c < 0 || c > 7) c = 0;
                int key = c * 10000 + status.getSvid(i);
                satV.add(key); satVc[c].add(key);
                boolean u = status.usedInFix(i);
                if (u) { used++; satU.add(key); satUc[c].add(key); }
                if (Build.VERSION.SDK_INT >= 26 && status.hasCarrierFrequencyHz(i)
                        && status.getCarrierFrequencyHz(i) < 1.3e9f) l5[c]++;
            }
            StringBuilder det = new StringBuilder("[");
            for (int k = 0; k < 8; k++) {
                if (k > 0) det.append(',');
                det.append('[').append(satVc[k].size()).append(',').append(satUc[k].size()).append(',').append(l5[k]).append(']');
            }
            det.append(']');
            if (web != null) web.evaluateJavascript("window.__nativeSats&&__nativeSats(" + used + "," + total + "," + det
                    + "," + satU.size() + "," + satV.size() + "," + (measRegistered ? 1 : 0) + ")", null);
        }
    };

    /*
     * Seguimiento completo (Android 12+): pide mediciones GNSS con fullTracking, lo que
     * impide que el chip apague el rastreo entre lecturas para ahorrar batería.
     * Las lecturas llegan a ritmo constante (normalmente 1 por segundo) y más estables.
     */
    private boolean fullTracking = true;
    private boolean measRegistered = false;
    private final GnssMeasurementsEvent.Callback measCallback = new GnssMeasurementsEvent.Callback() { };

    private void startFullTracking() {
        if (!fullTracking || measRegistered || Build.VERSION.SDK_INT < 31 || lm == null) return;
        try {
            GnssMeasurementRequest req = new GnssMeasurementRequest.Builder().setFullTracking(true).build();
            measRegistered = lm.registerGnssMeasurementsCallback(req, getMainExecutor(), measCallback);
        } catch (Exception e) {
            measRegistered = false;
        }
    }

    private void stopFullTracking() {
        if (!measRegistered || lm == null) return;
        try { lm.unregisterGnssMeasurementsCallback(measCallback); } catch (Exception ignored) { }
        measRegistered = false;
    }

    private void jsError(String msg) {
        if (web != null) web.evaluateJavascript("window.__nativeErr&&__nativeErr(" + org.json.JSONObject.quote(msg) + ")", null);
    }

    /* Motor de ubicación: "gps" (receptor directo) o "fused" (Android 12+: GPS + sensores de movimiento) */
    private String engine = "gps";
    private String primaryProvider = LocationManager.GPS_PROVIDER;

    private boolean fusedAvailable() {
        if (Build.VERSION.SDK_INT < 31) return false;
        if (lm == null) lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        return lm.getAllProviders().contains(LocationManager.FUSED_PROVIDER);
    }

    private void startNativeGps() {
        gpsWanted = true;
        if (gpsRunning) return;
        if (!hasLocation()) { requestLocation(); return; }
        if (lm == null) lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        try {
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER))
                jsError("La ubicación del teléfono está apagada. Actívala en Ajustes.");
            primaryProvider = LocationManager.GPS_PROVIDER;
            if ("fused".equals(engine)) {
                if (fusedAvailable()) primaryProvider = LocationManager.FUSED_PROVIDER;
                else jsError("Este Android no tiene el motor fusionado; se usa GPS directo.");
            }
            // 0 ms y 0 m: cada lectura que entregue el proveedor (normalmente 1 por segundo o más)
            lm.requestLocationUpdates(primaryProvider, 0, 0, gpsListener, Looper.getMainLooper());
            if (LocationManager.GPS_PROVIDER.equals(primaryProvider) && lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000, 0, gpsListener, Looper.getMainLooper());
            lm.registerGnssStatusCallback(gnssCallback);
            gpsRunning = true;
            startFullTracking();
        } catch (SecurityException e) {
            jsError("Permite la ubicación para usar el GPS");
        }
    }

    private void stopNativeGps(boolean keepWanted) {
        if (!keepWanted) gpsWanted = false;
        if (!gpsRunning || lm == null) return;
        lm.removeUpdates(gpsListener);
        lm.unregisterGnssStatusCallback(gnssCallback);
        stopFullTracking();
        gpsRunning = false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(0xFF1D2A33);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse t = satTile(request.getUrl());
                if (t != null) return t;
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                if (hasLocation()) {
                    callback.invoke(origin, true, false);
                } else {
                    pendingGeoOrigin = origin;
                    pendingGeoCallback = callback;
                    requestLocation();
                }
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "Elegir archivo de vértices"), REQ_OPEN_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        setContentView(web);
        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(START_URL);
        if (!hasLocation()) requestLocation();
    }

    /**
     * Mosaicos de imagen satelital: se guardan en el teléfono la primera vez que se ven,
     * y después se muestran desde ahí aunque no haya señal.
     */
    private WebResourceResponse satTile(Uri u) {
        if (!"server.arcgisonline.com".equals(u.getHost())) return null;
        String path = u.getPath();
        if (path == null || !path.contains("/World_Imagery/MapServer/tile/")) return null;
        String[] seg = path.substring(path.indexOf("/tile/") + 6).split("/");
        if (seg.length != 3) return null;
        for (String s : seg) if (!s.matches("\\d{1,8}")) return null;
        // "mosaicos2": la carpeta anterior podía tener cuadros grises de "sin datos"
        File dir = new File(getFilesDir(), "mosaicos2");
        File f = new File(dir, seg[0] + "_" + seg[1] + "_" + seg[2] + ".jpg");
        File none = new File(dir, seg[0] + "_" + seg[1] + "_" + seg[2] + ".none");
        try {
            if (f.length() > 0) return tileResponse(new FileInputStream(f));
            if (none.exists()) return noTile(); // ya sabemos que no hay imagen a este acercamiento
            HttpURLConnection c = (HttpURLConnection) new URL(u.toString()).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            int code = c.getResponseCode();
            if (code == 404) {
                c.disconnect();
                dir.mkdirs();
                none.createNewFile();
                return noTile();
            }
            if (code != 200) { c.disconnect(); return null; }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            }
            c.disconnect();
            byte[] data = bo.toByteArray();
            if (data.length > 0) {
                dir.mkdirs();
                File tmp = new File(dir, f.getName() + ".tmp");
                try (FileOutputStream fo = new FileOutputStream(tmp)) { fo.write(data); }
                tmp.renameTo(f);
            }
            return tileResponse(new ByteArrayInputStream(data));
        } catch (Exception e) {
            return null; // sin señal y sin copia guardada: el mapa queda sin ese mosaico
        }
    }

    private WebResourceResponse noTile() {
        java.util.Map<String, String> h = new java.util.HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", h, new ByteArrayInputStream(new byte[0]));
    }

    private WebResourceResponse tileResponse(InputStream in) {
        WebResourceResponse r = new WebResourceResponse("image/jpeg", null, in);
        java.util.Map<String, String> h = new java.util.HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Cache-Control", "max-age=31536000");
        r.setResponseHeaders(h);
        return r;
    }

    private boolean hasLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestLocation() {
        requestPermissions(new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_LOCATION && gpsWanted) {
            if (hasLocation()) startNativeGps();
            else { gpsWanted = false; jsError("Permite la ubicación para usar el GPS"); }
        }
        if (requestCode == REQ_LOCATION && pendingGeoCallback != null) {
            pendingGeoCallback.invoke(pendingGeoOrigin, hasLocation(), false);
            pendingGeoCallback = null;
            pendingGeoOrigin = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_OPEN_FILE) {
            if (fileCallback != null) {
                fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
                fileCallback = null;
            }
        } else if (requestCode == REQ_SAVE_FILE) {
            String text = pendingSaveText;
            pendingSaveText = null;
            if (resultCode != RESULT_OK || data == null || data.getData() == null || text == null) return;
            try (OutputStream os = getContentResolver().openOutputStream(data.getData())) {
                os.write(text.getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, "Archivo guardado", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "No se pudo guardar el archivo", Toast.LENGTH_LONG).show();
            }
        }
    }

    /** Puente entre la página y Android: archivos exportados y GPS nativo. */
    private class Bridge {
        @JavascriptInterface
        public void startGps() {
            runOnUiThread(new Runnable() { @Override public void run() { startNativeGps(); } });
        }

        @JavascriptInterface
        public void stopGps() {
            runOnUiThread(new Runnable() { @Override public void run() { stopNativeGps(false); } });
        }

        @JavascriptInterface
        public void setFullTracking(final boolean on) {
            runOnUiThread(new Runnable() { @Override public void run() {
                fullTracking = on;
                if (gpsRunning) { if (on) startFullTracking(); else stopFullTracking(); }
            } });
        }

        @JavascriptInterface
        public boolean fullTrackingSupported() {
            return Build.VERSION.SDK_INT >= 31;
        }

        @JavascriptInterface
        public boolean fusedSupported() {
            return fusedAvailable();
        }

        @JavascriptInterface
        public void setEngine(final String e) {
            runOnUiThread(new Runnable() { @Override public void run() {
                String ne = "fused".equals(e) ? "fused" : "gps";
                if (ne.equals(engine)) return;
                engine = ne;
                if (gpsRunning) { stopNativeGps(true); startNativeGps(); }
            } });
        }

        @JavascriptInterface
        public void saveFile(final String name, final String text, final String mime) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    pendingSaveText = text;
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType(mime == null || mime.isEmpty() ? "text/plain" : mime);
                    i.putExtra(Intent.EXTRA_TITLE, name);
                    try {
                        startActivityForResult(i, REQ_SAVE_FILE);
                    } catch (Exception e) {
                        pendingSaveText = null;
                        Toast.makeText(MainActivity.this, "No hay app para guardar archivos", Toast.LENGTH_LONG).show();
                    }
                }
            });
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        web.saveState(outState);
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopNativeGps(true); // ahorra batería en segundo plano; se reanuda al volver
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (gpsWanted) startNativeGps();
    }

    @Override
    protected void onDestroy() {
        stopNativeGps(false);
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
