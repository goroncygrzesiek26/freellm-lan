package com.freellmlan.router;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.BatteryManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public class RouterStore {

    public static class ProviderInfo {
        public String id;
        public String name;
        public String baseUrl;
        public boolean keyless;
        public boolean custom;
        public String keyUrl;
        public String defaultKey = "";
    }

    public static class ModelInfo {
        public String platform;
        public String modelId;
        public String displayName;
        public int intelligenceRank;
        public int speedRank;
        public String sizeLabel;
        public int contextWindow;
        public String quotaLabel;
        public boolean supportsTools;
        public boolean supportsVision;

        public String fullId() {
            return platform + ":" + modelId;
        }
    }

    public static class ModelMetrics {
        public long cooldownUntilMs = 0;
        public int successCount = 0;
        public int errorCount = 0;
        public int rateLimitHits = 0;
        public long avgLatencyMs = 0;
        public String lastError = "";
    }

    public static class RequestLog {
        public long ts;
        public String endpoint;
        public String requestedModel;
        public String resolvedModel;
        public int status;
        public long latencyMs;
        public String error;
    }

    private static volatile RouterStore instance;
    private final Context appContext;
    private final SharedPreferences prefs;

    private final Map<String, ProviderInfo> providers = new LinkedHashMap<>();
    private final List<ModelInfo> models = new ArrayList<>();
    private final Map<String, ModelMetrics> metrics = new ConcurrentHashMap<>();
    private final Map<String, Long> keyCooldowns = new ConcurrentHashMap<>();
    private final Map<String, Integer> keyRrIndex = new ConcurrentHashMap<>();
    private final LinkedList<RequestLog> recentLogs = new LinkedList<>();
    private final AtomicInteger totalRequests = new AtomicInteger(0);

    private volatile String catalogVersion = "bundled";
    private volatile boolean serverRunning = false;
    private volatile String lastServerError = "";

    private RouterStore(Context ctx) {
        this.appContext = ctx.getApplicationContext();
        this.prefs = appContext.getSharedPreferences("freellm_lan_prefs", Context.MODE_PRIVATE);
        ensureUnifiedKey();
        reloadCatalog();
    }

    public static RouterStore get(Context ctx) {
        if (instance == null) {
            synchronized (RouterStore.class) {
                if (instance == null) {
                    instance = new RouterStore(ctx);
                }
            }
        }
        return instance;
    }

    private void ensureUnifiedKey() {
        if (!prefs.contains("unified_api_key")) {
            regenerateUnifiedKey();
        }
    }

    public String regenerateUnifiedKey() {
        byte[] b = new byte[18];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder("fla_lan_");
        for (byte x : b) {
            sb.append(String.format("%02x", x));
        }
        String k = sb.toString();
        prefs.edit().putString("unified_api_key", k).apply();
        return k;
    }

    public String getUnifiedKey() { return prefs.getString("unified_api_key", ""); }
    public int getPort() { return prefs.getInt("server_port", 8787); }
    public void setPort(int port) {
        if (port < 1024 || port > 65535) port = 8787;
        prefs.edit().putInt("server_port", port).apply();
    }

    public String getRoutingMode() { return prefs.getString("routing_mode", "smart"); }
    public void setRoutingMode(String mode) {
        if (!"smart".equals(mode) && !"fast".equals(mode) && !"reliable".equals(mode)) mode = "smart";
        prefs.edit().putString("routing_mode", mode).apply();
    }

    public String getPinnedModel() { return prefs.getString("pinned_model", "auto"); }
    public void setPinnedModel(String m) {
        prefs.edit().putString("pinned_model", (m == null || m.trim().isEmpty()) ? "auto" : m.trim()).apply();
    }

    public boolean isBatteryGuard() { return prefs.getBoolean("battery_guard", true); }
    public void setBatteryGuard(boolean v) { prefs.edit().putBoolean("battery_guard", v).apply(); }

    public boolean isRequireAuth() { return prefs.getBoolean("require_auth", true); }
    public void setRequireAuth(boolean v) { prefs.edit().putBoolean("require_auth", v).apply(); }

    public List<String> getApiKeys(String platform) {
        List<String> out = new ArrayList<>();
        String json = prefs.getString("keys_" + platform, null);
        if (json != null) {
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    String k = arr.optString(i, "").trim();
                    if (!k.isEmpty() && !out.contains(k)) out.add(k);
                }
            } catch (Exception ignored) {}
        }
        // Migrate legacy single key if present
        String legacy = prefs.getString("key_" + platform, "").trim();
        if (!legacy.isEmpty() && !out.contains(legacy)) {
            out.add(legacy);
            saveKeyList(platform, out);
            prefs.edit().remove("key_" + platform).apply();
        }
        return out;
    }

    private void saveKeyList(String platform, List<String> list) {
        JSONArray arr = new JSONArray();
        for (String k : list) arr.put(k);
        prefs.edit().putString("keys_" + platform, arr.toString()).apply();
    }

    public String getApiKey(String platform) {
        List<String> list = getApiKeys(platform);
        return list.isEmpty() ? "" : list.get(0);
    }

    public synchronized void addApiKey(String platform, String key) {
        if (key == null || key.trim().isEmpty()) return;
        String clean = key.trim();
        List<String> list = getApiKeys(platform);
        if (!list.contains(clean)) {
            list.add(clean);
            saveKeyList(platform, list);
        }
    }

    public synchronized void removeApiKey(String platform, int index) {
        List<String> list = getApiKeys(platform);
        if (index >= 0 && index < list.size()) {
            String removed = list.remove(index);
            keyCooldowns.remove(platform + "::" + removed);
            saveKeyList(platform, list);
        }
    }

    public synchronized void setApiKey(String platform, String key) {
        if (key == null || key.trim().isEmpty()) {
            prefs.edit().remove("key_" + platform).remove("keys_" + platform).apply();
        } else {
            addApiKey(platform, key);
        }
    }

    public synchronized String pickNextKey(String platform, java.util.Set<String> triedKeys) {
        List<String> keys = getApiKeys(platform);
        if (keys.isEmpty()) return "";
        long now = System.currentTimeMillis();
        int n = keys.size();
        int start = keyRrIndex.getOrDefault(platform, 0) % n;

        // First pass: round-robin for non-cooled-down, untried key
        for (int i = 0; i < n; i++) {
            int idx = (start + i) % n;
            String k = keys.get(idx);
            if (triedKeys != null && triedKeys.contains(k)) continue;
            long cd = keyCooldowns.getOrDefault(platform + "::" + k, 0L);
            if (cd <= now) {
                keyRrIndex.put(platform, (idx + 1) % n);
                return k;
            }
        }
        // Second pass: any untried key (even if cooled down)
        for (int i = 0; i < n; i++) {
            int idx = (start + i) % n;
            String k = keys.get(idx);
            if (triedKeys != null && triedKeys.contains(k)) continue;
            keyRrIndex.put(platform, (idx + 1) % n);
            return k;
        }
        return null; // all keys for this provider already tried in this request
    }

    public void recordKeyFailure(String platform, String key, int httpStatus) {
        if (key == null || key.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (httpStatus == 429) {
            keyCooldowns.put(platform + "::" + key, now + 90_000L);
        } else if (httpStatus == 401 || httpStatus == 403) {
            keyCooldowns.put(platform + "::" + key, now + 300_000L);
        } else if (httpStatus >= 500 || httpStatus == 0) {
            keyCooldowns.put(platform + "::" + key, now + 20_000L);
        }
    }

    public void recordKeySuccess(String platform, String key) {
        if (key == null || key.isEmpty()) return;
        keyCooldowns.remove(platform + "::" + key);
    }

    public boolean hasUsableAuth(ProviderInfo p) {
        if (p == null) return false;
        return !getApiKeys(p.id).isEmpty() || p.keyless;
    }

    public boolean isServerRunning() { return serverRunning; }
    public void setServerRunning(boolean running) { this.serverRunning = running; }
    public String getLastServerError() { return lastServerError; }
    public void setLastServerError(String err) { this.lastServerError = err == null ? "" : err; }
    public int getTotalRequests() { return totalRequests.get(); }
    public String getCatalogVersion() { return catalogVersion; }

    public synchronized void reloadCatalog() {
        providers.clear();
        models.clear();
        try {
            String bundledRaw = readStream(appContext.getAssets().open("catalog.json"));
            File synced = new File(appContext.getFilesDir(), "catalog_synced.json");
            if (synced.exists() && synced.length() > 100) {
                String syncedRaw = readStream(new FileInputStream(synced));
                parseCatalogJson(syncedRaw);
                mergeMissingBundled(bundledRaw);
            } else {
                parseCatalogJson(bundledRaw);
            }
            loadCustomProviders();
        } catch (Exception e) {
            lastServerError = "Catalog load error: " + e.getMessage();
        }
    }

    private void mergeMissingBundled(String bundledRaw) {
        try {
            JSONObject root = new JSONObject(bundledRaw);
            JSONArray pArr = root.optJSONArray("providers");
            java.util.Set<String> addedProviders = new java.util.HashSet<>();
            if (pArr != null) {
                for (int i = 0; i < pArr.length(); i++) {
                    JSONObject o = pArr.getJSONObject(i);
                    String id = o.getString("id");
                    if (!providers.containsKey(id)) {
                        ProviderInfo p = new ProviderInfo();
                        p.id = id;
                        p.name = o.optString("name", p.id);
                        p.baseUrl = o.optString("baseUrl", "").replaceAll("/+$", "");
                        p.keyless = o.optBoolean("keyless", false);
                        p.keyUrl = o.optString("keyUrl", "");
                        p.defaultKey = o.optString("defaultKey", "");
                        p.custom = false;
                        if (!p.baseUrl.isEmpty()) {
                            providers.put(p.id, p);
                            addedProviders.add(p.id);
                        }
                    } else {
                        // Ensure defaultKey from bundled catalog is preserved
                        String dk = o.optString("defaultKey", "");
                        if (!dk.isEmpty()) providers.get(id).defaultKey = dk;
                    }
                }
            }
            java.util.Set<String> existingPlatforms = new java.util.HashSet<>();
            for (ModelInfo m : models) existingPlatforms.add(m.platform);
            JSONArray mArr = root.optJSONArray("models");
            if (mArr != null) {
                for (int i = 0; i < mArr.length(); i++) {
                    JSONObject o = mArr.getJSONObject(i);
                    String pid = o.optString("platform", "");
                    if (!providers.containsKey(pid)) continue;
                    if (existingPlatforms.contains(pid) && !addedProviders.contains(pid)) continue;
                    if (o.has("enabled") && !o.optBoolean("enabled", true)) continue;
                    ModelInfo m = new ModelInfo();
                    m.platform = pid;
                    m.modelId = o.optString("modelId", "");
                    if (m.modelId.isEmpty()) continue;
                    m.displayName = o.optString("displayName", m.modelId);
                    m.intelligenceRank = o.optInt("intelligenceRank", 999);
                    m.speedRank = o.optInt("speedRank", 999);
                    m.sizeLabel = o.optString("sizeLabel", "");
                    m.contextWindow = o.optInt("contextWindow", 0);
                    m.quotaLabel = o.optString("quotaLabel", "");
                    m.supportsTools = o.optBoolean("supportsTools", false);
                    m.supportsVision = o.optBoolean("supportsVision", false);
                    models.add(m);
                }
            }
        } catch (Exception ignored) {}
    }

    private void parseCatalogJson(String raw) throws Exception {
        JSONObject root = new JSONObject(raw);
        catalogVersion = root.optString("version", "bundled");

        JSONArray pArr = root.optJSONArray("providers");
        if (pArr != null) {
            for (int i = 0; i < pArr.length(); i++) {
                JSONObject o = pArr.getJSONObject(i);
                ProviderInfo p = new ProviderInfo();
                p.id = o.getString("id");
                p.name = o.optString("name", p.id);
                p.baseUrl = o.optString("baseUrl", "").replaceAll("/+$", "");
                p.keyless = o.optBoolean("keyless", false);
                p.keyUrl = o.optString("keyUrl", "");
                p.defaultKey = o.optString("defaultKey", "");
                p.custom = false;
                if (!p.baseUrl.isEmpty()) {
                    providers.put(p.id, p);
                }
            }
        }

        JSONArray mArr = root.optJSONArray("models");
        if (mArr != null) {
            for (int i = 0; i < mArr.length(); i++) {
                JSONObject o = mArr.getJSONObject(i);
                String pid = o.optString("platform", "");
                if (!providers.containsKey(pid)) continue;
                if (o.has("enabled") && !o.optBoolean("enabled", true)) continue;
                ModelInfo m = new ModelInfo();
                m.platform = pid;
                m.modelId = o.optString("modelId", "");
                if (m.modelId.isEmpty()) continue;
                m.displayName = o.optString("displayName", m.modelId);
                m.intelligenceRank = o.optInt("intelligenceRank", 999);
                m.speedRank = o.optInt("speedRank", 999);
                m.sizeLabel = o.optString("sizeLabel", "");
                m.contextWindow = o.optInt("contextWindow", 0);
                m.quotaLabel = o.optString("quotaLabel", "");
                m.supportsTools = o.optBoolean("supportsTools", false);
                m.supportsVision = o.optBoolean("supportsVision", false);
                models.add(m);
            }
        }
    }

    private void loadCustomProviders() {
        String raw = prefs.getString("custom_providers_json", "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                ProviderInfo p = new ProviderInfo();
                p.id = o.getString("id");
                p.name = o.optString("name", p.id);
                p.baseUrl = o.getString("baseUrl").replaceAll("/+$", "");
                p.keyless = o.optBoolean("keyless", false);
                p.custom = true;
                providers.put(p.id, p);

                String defModel = o.optString("defaultModel", "");
                if (!defModel.isEmpty()) {
                    ModelInfo m = new ModelInfo();
                    m.platform = p.id;
                    m.modelId = defModel;
                    m.displayName = defModel + " (" + p.name + ")";
                    m.intelligenceRank = 50;
                    m.speedRank = 20;
                    m.sizeLabel = "Custom";
                    m.contextWindow = 128000;
                    m.quotaLabel = "Custom endpoint";
                    models.add(m);
                }
            }
        } catch (Exception ignored) {}
    }

    public synchronized void addCustomProvider(String id, String name, String baseUrl, String apiKey, String defaultModel) throws Exception {
        String cleanId = id.toLowerCase().replaceAll("[^a-z0-9_-]", "");
        if (cleanId.isEmpty()) cleanId = "custom_" + (System.currentTimeMillis() % 10000);
        JSONArray arr = new JSONArray(prefs.getString("custom_providers_json", "[]"));
        JSONArray next = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            if (!cleanId.equals(o.optString("id"))) next.put(o);
        }
        JSONObject item = new JSONObject();
        item.put("id", cleanId);
        item.put("name", name == null || name.trim().isEmpty() ? cleanId : name.trim());
        item.put("baseUrl", baseUrl.trim().replaceAll("/+$", ""));
        item.put("keyless", apiKey == null || apiKey.trim().isEmpty());
        item.put("defaultModel", defaultModel == null ? "" : defaultModel.trim());
        next.put(item);
        prefs.edit().putString("custom_providers_json", next.toString()).apply();
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            setApiKey(cleanId, apiKey.trim());
        }
        reloadCatalog();
    }

    public synchronized void deleteCustomProvider(String id) throws Exception {
        JSONArray arr = new JSONArray(prefs.getString("custom_providers_json", "[]"));
        JSONArray next = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            if (!id.equals(o.optString("id"))) next.put(o);
        }
        prefs.edit().putString("custom_providers_json", next.toString()).apply();
        setApiKey(id, "");
        reloadCatalog();
    }

    public static final String CATALOG_FEED_URL =
            "https://raw.githubusercontent.com/goroncygrzesiek26/freellm-lan/main/assets/catalog.json";

    public String syncCatalogFromFeed() throws Exception {
        // Fetch our own self-hosted catalog (providers + models) directly from GitHub
        HttpURLConnection conn = (HttpURLConnection) new URL(CATALOG_FEED_URL).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("User-Agent", "FreeLLMLAN/1.1");
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        String body = readStream(conn.getInputStream());
        JSONObject feed = new JSONObject(body);
        JSONArray feedProviders = feed.optJSONArray("providers");
        JSONArray feedModels = feed.optJSONArray("models");
        if (feedModels == null || feedModels.length() == 0) {
            throw new Exception("Invalid catalog feed (empty models)");
        }

        JSONObject merged = new JSONObject();
        merged.put("version", feed.optString("version", "synced"));
        if (feedProviders != null && feedProviders.length() > 0) {
            merged.put("providers", feedProviders);
        } else {
            String bundledRaw = readStream(appContext.getAssets().open("catalog.json"));
            merged.put("providers", new JSONObject(bundledRaw).getJSONArray("providers"));
        }
        merged.put("models", feedModels);

        File synced = new File(appContext.getFilesDir(), "catalog_synced.json");
        try (FileOutputStream fos = new FileOutputStream(synced)) {
            fos.write(merged.toString().getBytes(StandardCharsets.UTF_8));
        }
        reloadCatalog();
        return catalogVersion;
    }

    public synchronized List<ProviderInfo> getProviders() {
        return new ArrayList<>(providers.values());
    }

    public synchronized ProviderInfo getProvider(String id) {
        return providers.get(id);
    }

    public synchronized List<ModelInfo> getModels() {
        return new ArrayList<>(models);
    }

    public ModelMetrics getMetrics(String fullId) {
        ModelMetrics m = metrics.get(fullId);
        if (m == null) {
            m = new ModelMetrics();
            metrics.put(fullId, m);
        }
        return m;
    }

    public void recordSuccess(String fullId, long latencyMs) {
        ModelMetrics m = getMetrics(fullId);
        synchronized (m) {
            m.successCount++;
            m.cooldownUntilMs = 0;
            m.lastError = "";
            if (m.avgLatencyMs == 0) m.avgLatencyMs = latencyMs;
            else m.avgLatencyMs = (m.avgLatencyMs * 3 + latencyMs) / 4;
        }
    }

    public void recordFailure(String fullId, int httpStatus, String err) {
        ModelMetrics m = getMetrics(fullId);
        synchronized (m) {
            m.errorCount++;
            m.lastError = err == null ? ("HTTP " + httpStatus) : err;
            long now = System.currentTimeMillis();
            if (httpStatus == 429) {
                m.rateLimitHits++;
                m.cooldownUntilMs = now + 90_000L; // 90s cooldown on 429
            } else if (httpStatus >= 500 || httpStatus == 0) {
                m.cooldownUntilMs = now + 30_000L; // 30s cooldown on server/network error
            } else if (httpStatus == 401 || httpStatus == 403 || httpStatus == 404) {
                m.cooldownUntilMs = now + 180_000L; // 3m cooldown on auth/missing model
            }
        }
    }

    public void addLog(String endpoint, String reqModel, String resModel, int status, long latencyMs, String err) {
        totalRequests.incrementAndGet();
        RequestLog log = new RequestLog();
        log.ts = System.currentTimeMillis();
        log.endpoint = endpoint;
        log.requestedModel = reqModel;
        log.resolvedModel = resModel;
        log.status = status;
        log.latencyMs = latencyMs;
        log.error = err == null ? "" : err;
        synchronized (recentLogs) {
            recentLogs.addFirst(log);
            while (recentLogs.size() > 60) recentLogs.removeLast();
        }
    }

    public List<RequestLog> getRecentLogs() {
        synchronized (recentLogs) {
            return new ArrayList<>(recentLogs);
        }
    }

    public int getBatteryPercent() {
        try {
            BatteryManager bm = (BatteryManager) appContext.getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                int lvl = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (lvl >= 0 && lvl <= 100) return lvl;
            }
        } catch (Exception ignored) {}
        return -1;
    }

    public boolean isCharging() {
        try {
            BatteryManager bm = (BatteryManager) appContext.getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) return bm.isCharging();
        } catch (Exception ignored) {}
        return false;
    }

    public static String getLanIpAddress() {
        try {
            String fallback = "127.0.0.1";
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName().toLowerCase();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")) {
                            return ip;
                        }
                        fallback = ip;
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return "127.0.0.1";
        }
    }

    public JSONObject buildStateJson() throws Exception {
        JSONObject root = new JSONObject();
        String ip = getLanIpAddress();
        int port = getPort();
        root.put("running", serverRunning);
        root.put("ip", ip);
        root.put("port", port);
        root.put("baseUrl", "http://" + ip + ":" + port + "/v1");
        root.put("connectUrl", "http://" + ip + ":" + port + "/connect");
        root.put("unifiedKey", getUnifiedKey());
        root.put("routingMode", getRoutingMode());
        root.put("pinnedModel", getPinnedModel());
        root.put("batteryGuard", isBatteryGuard());
        root.put("requireAuth", isRequireAuth());
        root.put("batteryPercent", getBatteryPercent());
        root.put("charging", isCharging());
        root.put("totalRequests", totalRequests.get());
        root.put("catalogVersion", catalogVersion);
        root.put("lastError", lastServerError);

        JSONArray pArr = new JSONArray();
        List<ProviderInfo> plist = getProviders();
        long nowKeys = System.currentTimeMillis();
        for (ProviderInfo p : plist) {
            JSONObject o = new JSONObject();
            o.put("id", p.id);
            o.put("name", p.name);
            o.put("baseUrl", p.baseUrl);
            o.put("keyless", p.keyless);
            o.put("custom", p.custom);
            o.put("keyUrl", p.keyUrl);
            List<String> keys = getApiKeys(p.id);
            o.put("hasKey", !keys.isEmpty());
            o.put("keyCount", keys.size());
            o.put("keyMasked", keys.isEmpty() ? "" : maskKey(keys.get(0)));
            JSONArray kArr = new JSONArray();
            for (int ki = 0; ki < keys.size(); ki++) {
                String kv = keys.get(ki);
                JSONObject ko = new JSONObject();
                ko.put("index", ki);
                ko.put("masked", maskKey(kv));
                long cd = keyCooldowns.getOrDefault(p.id + "::" + kv, 0L);
                ko.put("cooldownSec", Math.max(0, (cd - nowKeys) / 1000));
                kArr.put(ko);
            }
            o.put("keys", kArr);
            o.put("ready", hasUsableAuth(p));
            pArr.put(o);
        }
        root.put("providers", pArr);

        JSONArray mArr = new JSONArray();
        long now = System.currentTimeMillis();
        int readyCount = 0;
        for (ModelInfo m : getModels()) {
            ProviderInfo p = getProvider(m.platform);
            boolean ready = hasUsableAuth(p);
            if (ready) readyCount++;
            ModelMetrics mm = getMetrics(m.fullId());
            JSONObject o = new JSONObject();
            o.put("id", m.fullId());
            o.put("platform", m.platform);
            o.put("modelId", m.modelId);
            o.put("displayName", m.displayName);
            o.put("sizeLabel", m.sizeLabel);
            o.put("contextWindow", m.contextWindow);
            o.put("quotaLabel", m.quotaLabel);
            o.put("intelligenceRank", m.intelligenceRank);
            o.put("speedRank", m.speedRank);
            o.put("supportsTools", m.supportsTools);
            o.put("supportsVision", m.supportsVision);
            o.put("ready", ready);
            o.put("cooldownSec", Math.max(0, (mm.cooldownUntilMs - now) / 1000));
            o.put("successCount", mm.successCount);
            o.put("errorCount", mm.errorCount);
            o.put("avgLatencyMs", mm.avgLatencyMs);
            mArr.put(o);
        }
        root.put("readyModelCount", readyCount);
        root.put("totalModelCount", mArr.length());
        root.put("models", mArr);

        JSONArray lArr = new JSONArray();
        for (RequestLog l : getRecentLogs()) {
            JSONObject o = new JSONObject();
            o.put("ts", l.ts);
            o.put("endpoint", l.endpoint);
            o.put("requestedModel", l.requestedModel);
            o.put("resolvedModel", l.resolvedModel);
            o.put("status", l.status);
            o.put("latencyMs", l.latencyMs);
            o.put("error", l.error);
            lArr.put(o);
        }
        root.put("logs", lArr);
        return root;
    }

    public synchronized JSONObject exportKeysJson() throws Exception {
        JSONObject out = new JSONObject();
        out.put("format", "freellm-lan-keys-v1");
        JSONObject keysObj = new JSONObject();
        for (ProviderInfo p : providers.values()) {
            List<String> ks = getApiKeys(p.id);
            if (!ks.isEmpty()) {
                JSONArray arr = new JSONArray();
                for (String k : ks) arr.put(k);
                keysObj.put(p.id, arr);
            }
        }
        out.put("keys", keysObj);
        try {
            out.put("customProviders", new JSONArray(prefs.getString("custom_providers_json", "[]")));
        } catch (Exception e) {
            out.put("customProviders", new JSONArray());
        }
        return out;
    }

    public synchronized JSONObject importKeysBundle(String raw) throws Exception {
        int addedKeys = 0;
        int addedProviders = 0;
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) throw new Exception("Empty input");

        if (text.startsWith("{")) {
            JSONObject root = new JSONObject(text);
            // Import customProviders first if present
            JSONArray cps = root.optJSONArray("customProviders");
            if (cps != null) {
                for (int i = 0; i < cps.length(); i++) {
                    JSONObject cp = cps.optJSONObject(i);
                    if (cp == null) continue;
                    String baseUrl = cp.optString("baseUrl", "").trim();
                    if (baseUrl.isEmpty()) continue;
                    addCustomProvider(
                            cp.optString("id", ""),
                            cp.optString("name", ""),
                            baseUrl,
                            cp.optString("apiKey", ""),
                            cp.optString("defaultModel", "")
                    );
                    addedProviders++;
                }
            }
            // Import keys map (supports {"keys": {"google": [...]}} or direct {"google": [...]})
            JSONObject keysObj = root.has("keys") ? root.optJSONObject("keys") : root;
            if (keysObj != null) {
                java.util.Iterator<String> it = keysObj.keys();
                while (it.hasNext()) {
                    String pid = it.next().trim().toLowerCase();
                    if ("format".equals(pid) || "customproviders".equals(pid)) continue;
                    Object val = keysObj.opt(pid);
                    List<String> before = getApiKeys(pid);
                    if (val instanceof JSONArray) {
                        JSONArray arr = (JSONArray) val;
                        for (int i = 0; i < arr.length(); i++) {
                            String k = arr.optString(i, "").trim();
                            if (!k.isEmpty() && !before.contains(k)) {
                                addApiKey(pid, k);
                                before.add(k);
                                addedKeys++;
                            }
                        }
                    } else if (val instanceof String) {
                        String k = ((String) val).trim();
                        if (!k.isEmpty() && !before.contains(k)) {
                            addApiKey(pid, k);
                            addedKeys++;
                        }
                    }
                }
            }
        } else {
            // Parse .env / key=value lines (e.g. GOOGLE_API_KEY=..., GROQ_API_KEY=..., xkiro=sk-...)
            String[] lines = text.split("\\r?\\n");
            for (String line : lines) {
                String l = line.trim();
                if (l.isEmpty() || l.startsWith("#")) continue;
                if (l.startsWith("export ")) l = l.substring(7).trim();
                int eq = l.indexOf('=');
                if (eq <= 0) continue;
                String rawKey = l.substring(0, eq).trim().toLowerCase();
                String val = l.substring(eq + 1).trim();
                if ((val.startsWith("\"") && val.endsWith("\"")) || (val.startsWith("'") && val.endsWith("'"))) {
                    if (val.length() >= 2) val = val.substring(1, val.length() - 1);
                }
                if (val.isEmpty()) continue;

                // Normalize common env names to provider IDs
                String pid = rawKey
                        .replace("_api_key", "")
                        .replace("_key", "")
                        .replace("_token", "")
                        .replaceAll("_[0-9]+$", "");
                if ("gemini".equals(pid)) pid = "google";
                if ("nvapi".equals(pid) || "nvidia_nim".equals(pid)) pid = "nvidia";
                if ("hf".equals(pid)) pid = "huggingface";

                List<String> before = getApiKeys(pid);
                if (!before.contains(val)) {
                    addApiKey(pid, val);
                    addedKeys++;
                }
            }
        }

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("addedKeys", addedKeys);
        res.put("addedProviders", addedProviders);
        return res;
    }

    private static String maskKey(String k) {
        if (k == null || k.isEmpty()) return "";
        if (k.length() <= 8) return "••••";
        return k.substring(0, 4) + "••••" + k.substring(k.length() - 4);
    }

    public static String readStream(InputStream is) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) {
            baos.write(buf, 0, n);
        }
        is.close();
        return baos.toString("UTF-8");
    }
}
