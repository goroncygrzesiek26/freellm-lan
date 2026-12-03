package com.freellmlan.router;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LanHttpServer {

    public interface RequestListener {
        void onRequestHandled();
    }

    private final Context context;
    private final RouterStore store;
    private final ModelRouter router;
    private final RequestListener listener;

    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;
    private Thread acceptThread;
    private ExecutorService pool;

    public LanHttpServer(Context context, RouterStore store, RequestListener listener) {
        this.context = context.getApplicationContext();
        this.store = store;
        this.router = new ModelRouter(store);
        this.listener = listener;
    }

    public synchronized void start(int port) throws IOException {
        if (running) return;
        serverSocket = new ServerSocket(port, 64, InetAddress.getByName("0.0.0.0"));
        serverSocket.setReuseAddress(true);
        running = true;
        store.setServerRunning(true);
        store.setLastServerError("");
        pool = Executors.newCachedThreadPool();

        acceptThread = new Thread(() -> {
            while (running) {
                try {
                    Socket sock = serverSocket.accept();
                    sock.setSoTimeout(60_000);
                    pool.execute(() -> handleClient(sock));
                } catch (IOException e) {
                    if (running) {
                        store.setLastServerError("Accept error: " + e.getMessage());
                    }
                    break;
                }
            }
        }, "FreeLLM-Accept");
        acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        store.setServerRunning(false);
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {}
        serverSocket = null;
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    public boolean isRunning() {
        return running;
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String reqLine = readLine(in);
            if (reqLine == null || reqLine.trim().isEmpty()) return;
            String[] parts = reqLine.trim().split("\\s+");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.US);
            String fullPath = parts[1];
            String path = fullPath.contains("?") ? fullPath.substring(0, fullPath.indexOf('?')) : fullPath;
            // Normalize double /v1/v1/ prefix (e.g. Anthropic SDK when base_url already ends with /v1)
            if (path.startsWith("/v1/v1/")) {
                path = path.substring(3);
            }

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                            line.substring(colon + 1).trim());
                }
            }

            if ("OPTIONS".equals(method)) {
                sendCorsPreflight(out);
                return;
            }

            byte[] bodyBytes = readBody(in, headers);
            String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8);

            // Public unauthenticated endpoints
            if ("GET".equals(method) && "/api/ping".equals(path)) {
                JSONObject pong = new JSONObject();
                pong.put("ok", true);
                pong.put("service", "FreeLLM LAN");
                pong.put("version", "1.4.0");
                pong.put("modelsReady", store.buildStateJson().optInt("readyModelCount", 0));
                sendJson(out, 200, pong.toString());
                return;
            }

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                String html = RouterStore.readStream(context.getAssets().open("dashboard.html"));
                sendHtml(out, 200, html);
                return;
            }

            if ("GET".equals(method) && "/connect".equals(path)) {
                sendHtml(out, 200, buildConnectHtml());
                return;
            }

            // Admin dashboard API (for LAN browser management)
            if (path.startsWith("/admin/")) {
                handleAdmin(method, path, bodyStr, out);
                return;
            }

            // OpenAI & Anthropic API endpoints (auth check)
            if (path.startsWith("/v1/")) {
                if (store.isRequireAuth() && !isAuthorized(headers)) {
                    sendJson(out, 401, "{\"error\":{\"message\":\"Invalid API key. Use the unified key shown on the FreeLLM LAN dashboard.\",\"type\":\"authentication_error\"}}");
                    return;
                }

                if ("GET".equals(method) && "/v1/models".equals(path)) {
                    handleListModels(out);
                    notifyHandled();
                    return;
                }

                if ("POST".equals(method) && "/v1/chat/completions".equals(path)) {
                    handleOpenAiChat(bodyStr, out);
                    notifyHandled();
                    return;
                }

                if ("POST".equals(method) && "/v1/responses".equals(path)) {
                    handleOpenAiResponses(bodyStr, out);
                    notifyHandled();
                    return;
                }

                if ("POST".equals(method) && "/v1/messages".equals(path)) {
                    handleAnthropicMessages(bodyStr, out);
                    notifyHandled();
                    return;
                }

                if ("POST".equals(method) && "/v1/messages/count_tokens".equals(path)) {
                    int est = Math.max(1, bodyStr.length() / 4);
                    sendJson(out, 200, "{\"input_tokens\":" + est + "}");
                    return;
                }

                sendJson(out, 404, "{\"error\":{\"message\":\"Unknown endpoint: " + path + "\",\"type\":\"invalid_request_error\"}}");
                return;
            }

            sendJson(out, 404, "{\"error\":{\"message\":\"Not Found\"}}");
        } catch (Exception ignored) {
        }
    }

    private void handleAdmin(String method, String path, String bodyStr, OutputStream out) throws Exception {
        if ("GET".equals(method) && "/admin/state".equals(path)) {
            sendJson(out, 200, store.buildStateJson().toString());
            return;
        }
        if ("POST".equals(method) && "/admin/keys".equals(path)) {
            JSONObject req = new JSONObject(bodyStr);
            String action = req.optString("action", "add");
            String plat = req.getString("platform");
            if ("remove".equals(action)) {
                store.removeApiKey(plat, req.optInt("index", 0));
            } else {
                String k = req.optString("apiKey", "").trim();
                if (!k.isEmpty()) store.addApiKey(plat, k);
            }
            sendJson(out, 200, store.buildStateJson().toString());
            return;
        }
        if ("POST".equals(method) && "/admin/test-key".equals(path)) {
            JSONObject req = new JSONObject(bodyStr);
            JSONObject res = router.testProviderKey(req.getString("platform"));
            sendJson(out, 200, res.toString());
            return;
        }
        if ("POST".equals(method) && "/admin/settings".equals(path)) {
            JSONObject req = new JSONObject(bodyStr);
            if (req.has("port")) store.setPort(req.getInt("port"));
            if (req.has("routingMode")) store.setRoutingMode(req.getString("routingMode"));
            if (req.has("pinnedModel")) store.setPinnedModel(req.getString("pinnedModel"));
            if (req.has("batteryGuard")) store.setBatteryGuard(req.getBoolean("batteryGuard"));
            if (req.has("requireAuth")) store.setRequireAuth(req.getBoolean("requireAuth"));
            if (req.optBoolean("regenerateKey", false)) store.regenerateUnifiedKey();
            sendJson(out, 200, store.buildStateJson().toString());
            return;
        }
        if ("POST".equals(method) && "/admin/custom-provider".equals(path)) {
            JSONObject req = new JSONObject(bodyStr);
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
            sendJson(out, 200, store.buildStateJson().toString());
            return;
        }
        if ("GET".equals(method) && "/admin/export-keys".equals(path)) {
            sendJson(out, 200, store.exportKeysJson().toString(2));
            return;
        }
        if ("POST".equals(method) && "/admin/import-keys".equals(path)) {
            try {
                JSONObject req = new JSONObject(bodyStr);
                String raw = req.has("raw") ? req.optString("raw", "") : bodyStr;
                JSONObject res = store.importKeysBundle(raw);
                res.put("state", store.buildStateJson());
                sendJson(out, 200, res.toString());
            } catch (Exception e) {
                sendJson(out, 400, "{\"ok\":false,\"error\":" + JSONObject.quote(e.getMessage()) + "}");
            }
            return;
        }
        if ("POST".equals(method) && "/admin/sync-catalog".equals(path)) {
            try {
                String ver = store.syncCatalogFromFeed();
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("version", ver);
                sendJson(out, 200, ok.toString());
            } catch (Exception e) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", e.getMessage());
                sendJson(out, 502, err.toString());
            }
            return;
        }
        if ("POST".equals(method) && "/admin/chat-test".equals(path)) {
            JSONObject req = new JSONObject(bodyStr);
            JSONObject oai = new JSONObject();
            oai.put("model", req.optString("model", "auto"));
            oai.put("max_tokens", 256);
            JSONArray msgs = new JSONArray();
            JSONObject um = new JSONObject();
            um.put("role", "user");
            um.put("content", req.optString("prompt", "Hello! Reply in one short sentence."));
            msgs.put(um);
            oai.put("messages", msgs);
            ModelRouter.UpstreamResult r = router.executeOpenAiNonStream(oai, "/admin/chat-test");
            JSONObject resp = new JSONObject();
            resp.put("ok", r.status >= 200 && r.status < 300);
            resp.put("status", r.status);
            resp.put("resolvedModel", r.resolvedModel != null ? r.resolvedModel : "");
            resp.put("latencyMs", r.latencyMs);
            if (r.status >= 200 && r.status < 300 && r.body != null) {
                try {
                    JSONObject parsed = new JSONObject(r.body);
                    String reply = parsed.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "");
                    resp.put("reply", reply);
                } catch (Exception e) {
                    resp.put("reply", r.body);
                }
            } else {
                resp.put("error", r.error);
            }
            sendJson(out, 200, resp.toString());
            return;
        }
        sendJson(out, 404, "{\"error\":\"Unknown admin route\"}");
    }

    private void handleListModels(OutputStream out) throws Exception {
        JSONObject root = new JSONObject();
        root.put("object", "list");
        JSONArray data = new JSONArray();

        JSONObject autoObj = new JSONObject();
        autoObj.put("id", "auto");
        autoObj.put("object", "model");
        autoObj.put("owned_by", "freellm-lan-router");
        data.put(autoObj);

        List<RouterStore.ModelInfo> list = store.getModels();
        for (RouterStore.ModelInfo m : list) {
            RouterStore.ProviderInfo p = store.getProvider(m.platform);
            if (!store.hasUsableAuth(p)) continue;
            JSONObject o = new JSONObject();
            o.put("id", m.fullId());
            o.put("object", "model");
            o.put("owned_by", m.platform);
            o.put("display_name", m.displayName);
            data.put(o);
        }
        root.put("data", data);
        sendJson(out, 200, root.toString());
    }

    private void handleOpenAiChat(String bodyStr, OutputStream out) throws Exception {
        JSONObject req;
        try {
            req = new JSONObject(bodyStr);
        } catch (Exception e) {
            sendJson(out, 400, "{\"error\":{\"message\":\"Invalid JSON body\"}}");
            return;
        }
        boolean stream = req.optBoolean("stream", false);
        if (stream) {
            boolean ok = router.executeOpenAiStream(req, out, "/v1/chat/completions");
            if (!ok) {
                sendJson(out, 502, "{\"error\":{\"message\":\"All upstream streaming candidates failed\",\"type\":\"upstream_error\"}}");
            }
            return;
        }
        ModelRouter.UpstreamResult r = router.executeOpenAiNonStream(req, "/v1/chat/completions");
        if (r.status >= 200 && r.status < 300 && r.body != null) {
            sendJsonWithHeader(out, r.status, r.body, "X-FreeLLM-Model", r.resolvedModel);
        } else {
            JSONObject err = new JSONObject();
            JSONObject inner = new JSONObject();
            inner.put("message", r.error != null ? r.error : "Upstream failed");
            inner.put("type", "upstream_error");
            err.put("error", inner);
            sendJson(out, r.status > 0 ? r.status : 502, err.toString());
        }
    }

    private void handleOpenAiResponses(String bodyStr, OutputStream out) throws Exception {
        JSONObject req;
        try {
            req = new JSONObject(bodyStr);
        } catch (Exception e) {
            sendJson(out, 400, "{\"error\":{\"message\":\"Invalid JSON body\",\"type\":\"invalid_request_error\"}}");
            return;
        }
        boolean stream = req.optBoolean("stream", false);
        if (stream) {
            boolean ok = router.executeResponsesStream(req, out);
            if (!ok) {
                sendJson(out, 502, "{\"error\":{\"message\":\"All upstream streaming candidates failed\",\"type\":\"upstream_error\"}}");
            }
            return;
        }
        JSONObject oaiReq = router.convertResponsesToOpenAi(req);
        ModelRouter.UpstreamResult r = router.executeOpenAiNonStream(oaiReq, "/v1/responses");
        if (r.status >= 200 && r.status < 300 && r.body != null) {
            JSONObject respJson = router.convertOpenAiToResponses(r.body, r.resolvedModel);
            sendJsonWithHeader(out, 200, respJson.toString(), "X-FreeLLM-Model", r.resolvedModel);
        } else {
            JSONObject err = new JSONObject();
            JSONObject inner = new JSONObject();
            inner.put("message", r.error != null ? r.error : "Upstream failed");
            inner.put("type", "upstream_error");
            err.put("error", inner);
            sendJson(out, r.status > 0 ? r.status : 502, err.toString());
        }
    }

    private void handleAnthropicMessages(String bodyStr, OutputStream out) throws Exception {
        JSONObject req;
        try {
            req = new JSONObject(bodyStr);
        } catch (Exception e) {
            sendJson(out, 400, "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Invalid JSON body\"}}");
            return;
        }
        boolean stream = req.optBoolean("stream", false);
        if (stream) {
            boolean ok = router.executeAnthropicStream(req, out);
            if (!ok) {
                sendJson(out, 502, "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"All upstream candidates failed\"}}");
            }
            return;
        }
        JSONObject oaiReq = router.convertAnthropicToOpenAi(req);
        ModelRouter.UpstreamResult r = router.executeOpenAiNonStream(oaiReq, "/v1/messages");
        if (r.status >= 200 && r.status < 300 && r.body != null) {
            JSONObject anthResp = router.convertOpenAiToAnthropic(r.body, r.resolvedModel);
            sendJsonWithHeader(out, 200, anthResp.toString(), "X-FreeLLM-Model", r.resolvedModel);
        } else {
            JSONObject err = new JSONObject();
            err.put("type", "error");
            JSONObject inner = new JSONObject();
            inner.put("type", "api_error");
            inner.put("message", r.error != null ? r.error : "Upstream failed");
            err.put("error", inner);
            sendJson(out, r.status > 0 ? r.status : 502, err.toString());
        }
    }

    private boolean isAuthorized(Map<String, String> headers) {
        String expected = store.getUnifiedKey();
        if (expected == null || expected.isEmpty()) return true;
        String auth = headers.get("authorization");
        if (auth != null && auth.toLowerCase(Locale.US).startsWith("bearer ")) {
            if (expected.equals(auth.substring(7).trim())) return true;
        }
        String xKey = headers.get("x-api-key");
        return xKey != null && expected.equals(xKey.trim());
    }

    private void notifyHandled() {
        if (listener != null) {
            try { listener.onRequestHandled(); } catch (Exception ignored) {}
        }
    }

    private String buildConnectHtml() {
        String ip = RouterStore.getLanIpAddress();
        int port = store.getPort();
        String baseUrl = "http://" + ip + ":" + port + "/v1";
        String key = store.getUnifiedKey();
        return "<!doctype html><html lang='pl'><head><meta charset='utf-8'>" +
                "<meta name='viewport' content='width=device-width,initial-scale=1'>" +
                "<title>FreeLLM LAN — Połączenie</title>" +
                "<style>body{font-family:system-ui,sans-serif;background:#0b0d10;color:#f3f4f6;max-width:720px;margin:0 auto;padding:24px}" +
                ".card{background:#12161c;border:1px solid #242b35;border-radius:14px;padding:16px;margin:14px 0}" +
                "code,pre{background:#090b0e;border:1px solid #1f252e;border-radius:8px;padding:10px;display:block;overflow-x:auto;color:#34d399;font-size:13px}" +
                "a{color:#10b981}</style></head><body>" +
                "<h2>FreeLLM LAN Router</h2>" +
                "<p>Twój telefon działa jako lokalny endpoint OpenAI + Anthropic z automatycznym routingiem i failoverem.</p>" +
                "<div class='card'><b>Base URL:</b><code>" + baseUrl + "</code><br><b>API Key:</b><code>" + key + "</code></div>" +
                "<div class='card'><b>curl (OpenAI):</b><pre>curl " + baseUrl + "/chat/completions \\\n  -H \"Authorization: Bearer " + key + "\" \\\n  -H \"Content-Type: application/json\" \\\n  -d '{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"Cześć!\"}]}'</pre></div>" +
                "<div class='card'><b>Python (OpenAI SDK):</b><pre>from openai import OpenAI\nclient = OpenAI(base_url=\"" + baseUrl + "\", api_key=\"" + key + "\")\nprint(client.chat.completions.create(model=\"auto\", messages=[{\"role\":\"user\",\"content\":\"Cześć!\"}]).choices[0].message.content)</pre></div>" +
                "<div class='card'><b>Python (Anthropic SDK):</b><pre>from anthropic import Anthropic\nclient = Anthropic(base_url=\"http://" + ip + ":" + port + "\", api_key=\"" + key + "\")\nprint(client.messages.create(model=\"auto\", max_tokens=256, messages=[{\"role\":\"user\",\"content\":\"Cześć!\"}]).content[0].text)</pre></div>" +
                "<p><a href='/'>← Otwórz pełny Dashboard</a></p></body></html>";
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return baos.toString("UTF-8");
    }

    private static byte[] readBody(InputStream in, Map<String, String> headers) throws IOException {
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            while (true) {
                String szLine = readLine(in);
                if (szLine == null) break;
                int semi = szLine.indexOf(';');
                if (semi >= 0) szLine = szLine.substring(0, semi);
                int sz = Integer.parseInt(szLine.trim(), 16);
                if (sz <= 0) {
                    readLine(in);
                    break;
                }
                byte[] chunk = readExact(in, sz);
                out.write(chunk);
                readLine(in);
            }
            return out.toByteArray();
        }
        String cl = headers.get("content-length");
        if (cl != null) {
            int len = Integer.parseInt(cl.trim());
            if (len > 0 && len < 16 * 1024 * 1024) {
                return readExact(in, len);
            }
        }
        return new byte[0];
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n == -1) break;
            off += n;
        }
        return buf;
    }

    private static void sendCorsPreflight(OutputStream out) throws IOException {
        String resp = "HTTP/1.1 204 No Content\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Authorization, Content-Type, X-Api-Key, anthropic-version\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void sendJson(OutputStream out, int code, String json) throws IOException {
        sendJsonWithHeader(out, code, json, null, null);
    }

    private static void sendJsonWithHeader(OutputStream out, int code, String json, String extraName, String extraVal) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(code).append(" ").append(reason(code)).append("\r\n");
        hdr.append("Content-Type: application/json; charset=utf-8\r\n");
        hdr.append("Content-Length: ").append(b.length).append("\r\n");
        hdr.append("Access-Control-Allow-Origin: *\r\n");
        hdr.append("Access-Control-Allow-Headers: Authorization, Content-Type, X-Api-Key, anthropic-version\r\n");
        if (extraName != null && extraVal != null) {
            hdr.append(extraName).append(": ").append(extraVal).append("\r\n");
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
    }

    private static void sendHtml(OutputStream out, int code, String html) throws IOException {
        byte[] b = html.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " " + reason(code) + "\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: " + b.length + "\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 429: return "Too Many Requests";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            default: return "Error";
        }
    }
}
