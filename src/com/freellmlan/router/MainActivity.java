package com.freellmlan.router;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {

    private WebView webView;
    private RouterStore store;
    private ModelRouter router;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(Color.parseColor("#0B0D10"));
            getWindow().setNavigationBarColor(Color.parseColor("#0B0D10"));
        }

        store = RouterStore.get(this);
        router = new ModelRouter(store);

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
            }
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0B0D10"));
        root.setFitsSystemWindows(true);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0B0D10"));
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setBuiltInZoomControls(false);

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                Log.d("FreeLLMWeb", cm.message() + " @" + cm.lineNumber());
                return true;
            }
        });
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        webView.loadUrl("file:///android_asset/dashboard.html");
    }

    public class AndroidBridge {

        @JavascriptInterface
        public String getState() {
            try {
                return store.buildStateJson().toString();
            } catch (Exception e) {
                return "{\"error\":" + JSONObject.quote(e.getMessage()) + "}";
            }
        }

        @JavascriptInterface
        public String toggleServer(boolean start) {
            Intent i = new Intent(MainActivity.this, LanForegroundService.class);
            i.setAction(start ? LanForegroundService.ACTION_START : LanForegroundService.ACTION_STOP);
            if (start) {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                else startService(i);
            } else {
                startService(i);
            }
            try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            return getState();
        }

        @JavascriptInterface
        public String saveKey(String platform, String apiKey) {
            if (apiKey != null && !apiKey.trim().isEmpty()) {
                store.addApiKey(platform, apiKey.trim());
            }
            return getState();
        }

        @JavascriptInterface
        public String removeKey(String platform, int index) {
            store.removeApiKey(platform, index);
            return getState();
        }

        @JavascriptInterface
        public String exportKeys() {
            try {
                return store.exportKeysJson().toString(2);
            } catch (Exception e) {
                return "{\"error\":" + JSONObject.quote(e.getMessage()) + "}";
            }
        }

        @JavascriptInterface
        public String importKeys(String raw) {
            try {
                JSONObject res = store.importKeysBundle(raw);
                res.put("state", store.buildStateJson());
                return res.toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(e.getMessage()) + "}";
            }
        }

        @JavascriptInterface
        public String testKey(String platform) {
            return router.testProviderKey(platform).toString();
        }

        @JavascriptInterface
        public String saveSettings(String jsonStr) {
            try {
                JSONObject req = new JSONObject(jsonStr);
                boolean portChanged = req.has("port") && req.getInt("port") != store.getPort();
                if (req.has("port")) store.setPort(req.getInt("port"));
                if (req.has("routingMode")) store.setRoutingMode(req.getString("routingMode"));
                if (req.has("pinnedModel")) store.setPinnedModel(req.getString("pinnedModel"));
                if (req.has("batteryGuard")) store.setBatteryGuard(req.getBoolean("batteryGuard"));
                if (req.has("requireAuth")) store.setRequireAuth(req.getBoolean("requireAuth"));
                if (req.optBoolean("regenerateKey", false)) store.regenerateUnifiedKey();
                if (portChanged && store.isServerRunning()) {
                    toggleServer(false);
                    Thread.sleep(250);
                    toggleServer(true);
                }
            } catch (Exception e) {
                store.setLastServerError(e.getMessage());
            }
            return getState();
        }

        @JavascriptInterface
        public String addCustomProvider(String jsonStr) {
            try {
                JSONObject req = new JSONObject(jsonStr);
                if ("delete".equals(req.optString("action"))) {
                    store.deleteCustomProvider(req.getString("id"));
                } else {
                    store.addCustomProvider(
                            req.optString("id", ""),
                            req.optString("name", ""),
                            req.getString("baseUrl"),
                            req.optString("apiKey", ""),
                            req.optString("defaultModel", "")
                    );
                }
            } catch (Exception e) {
                store.setLastServerError(e.getMessage());
            }
            return getState();
        }

        @JavascriptInterface
        public String syncCatalog() {
            JSONObject out = new JSONObject();
            try {
                String ver = store.syncCatalogFromFeed();
                out.put("ok", true);
                out.put("version", ver);
            } catch (Exception e) {
                try {
                    out.put("ok", false);
                    out.put("error", e.getMessage());
                } catch (Exception ignored) {}
            }
            return out.toString();
        }

        @JavascriptInterface
        public String chatTest(String model, String prompt) {
            JSONObject out = new JSONObject();
            try {
                JSONObject oai = new JSONObject();
                oai.put("model", model == null || model.isEmpty() ? "auto" : model);
                oai.put("max_tokens", 256);
                JSONArray msgs = new JSONArray();
                JSONObject um = new JSONObject();
                um.put("role", "user");
                um.put("content", prompt);
                msgs.put(um);
                oai.put("messages", msgs);

                ModelRouter.UpstreamResult r = router.executeOpenAiNonStream(oai, "/app/test");
                out.put("ok", r.status >= 200 && r.status < 300);
                out.put("status", r.status);
                out.put("resolvedModel", r.resolvedModel != null ? r.resolvedModel : "");
                out.put("latencyMs", r.latencyMs);
                if (r.status >= 200 && r.status < 300 && r.body != null) {
                    try {
                        JSONObject parsed = new JSONObject(r.body);
                        String reply = parsed.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "");
                        out.put("reply", reply);
                    } catch (Exception e) {
                        out.put("reply", r.body);
                    }
                } else {
                    out.put("error", r.error);
                }
            } catch (Exception e) {
                try {
                    out.put("ok", false);
                    out.put("error", e.getMessage());
                } catch (Exception ignored) {}
            }
            return out.toString();
        }

        @JavascriptInterface
        public void copyText(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("FreeLLM LAN", text));
                    boolean pl = java.util.Locale.getDefault().getLanguage().toLowerCase().startsWith("pl");
                    Toast.makeText(MainActivity.this, pl ? "Skopiowano!" : "Copied!", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void setKeepScreenOn(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public String remoteRequest(String baseUrl, String password, String method, String path, String bodyJson) {
            try {
                String cleanBase = (baseUrl == null ? "" : baseUrl.trim()).replaceAll("/+$", "");
                if (cleanBase.endsWith("/v1")) cleanBase = cleanBase.substring(0, cleanBase.length() - 3);
                if (cleanBase.isEmpty()) return "{\"error\":\"Empty remote URL\"}";
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(cleanBase + path).openConnection();
                conn.setRequestMethod(method == null ? "GET" : method.toUpperCase());
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(45000);
                conn.setRequestProperty("User-Agent", "FreeLLMLAN-Android/1.4");
                conn.setRequestProperty("Accept", "application/json");
                if (password != null && !password.isEmpty()) {
                    String creds = "admin:" + password;
                    String b64 = android.util.Base64.encodeToString(creds.getBytes(java.nio.charset.StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
                    conn.setRequestProperty("Authorization", "Basic " + b64);
                }
                if ("POST".equalsIgnoreCase(method)) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    byte[] out = (bodyJson == null ? "{}" : bodyJson).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    try (java.io.OutputStream os = conn.getOutputStream()) {
                        os.write(out);
                    }
                }
                int code = conn.getResponseCode();
                java.io.InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                String resp = is != null ? RouterStore.readStream(is) : "";
                if (code == 401) {
                    return "{\"_remoteError\":\"HTTP 401 Unauthorized (check ADMIN_PASSWORD)\"}";
                }
                if (code < 200 || code >= 300) {
                    return "{\"_remoteError\":" + JSONObject.quote("HTTP " + code + ": " + resp) + "}";
                }
                return resp;
            } catch (Exception e) {
                return "{\"_remoteError\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }
    }
}
