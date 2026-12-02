package com.freellmlan.router;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public class ModelRouter {

    public static class Candidate {
        public final RouterStore.ProviderInfo provider;
        public final RouterStore.ModelInfo model;
        public final double score;

        public Candidate(RouterStore.ProviderInfo p, RouterStore.ModelInfo m, double s) {
            this.provider = p;
            this.model = m;
            this.score = s;
        }
    }

    public static class UpstreamResult {
        public int status;
        public String body;
        public String resolvedModel;
        public String error;
        public long latencyMs;
    }

    private final RouterStore store;

    public ModelRouter(RouterStore store) {
        this.store = store;
    }

    public List<Candidate> selectCandidates(String requestedModel) {
        String req = (requestedModel == null || requestedModel.trim().isEmpty()) ? "auto" : requestedModel.trim();
        if ("auto".equalsIgnoreCase(req) && !"auto".equalsIgnoreCase(store.getPinnedModel())) {
            req = store.getPinnedModel();
        }

        List<RouterStore.ModelInfo> all = store.getModels();
        long now = System.currentTimeMillis();
        String mode = store.getRoutingMode();

        // Explicit platform:modelId
        if (!"auto".equalsIgnoreCase(req) && req.contains(":")) {
            int idx = req.indexOf(':');
            String pid = req.substring(0, idx);
            String mid = req.substring(idx + 1);
            RouterStore.ProviderInfo p = store.getProvider(pid);
            if (p != null && store.hasUsableAuth(p)) {
                RouterStore.ModelInfo matched = null;
                for (RouterStore.ModelInfo m : all) {
                    if (m.platform.equals(pid) && m.modelId.equals(mid)) {
                        matched = m;
                        break;
                    }
                }
                if (matched == null) {
                    matched = new RouterStore.ModelInfo();
                    matched.platform = pid;
                    matched.modelId = mid;
                    matched.displayName = mid;
                }
                return Collections.singletonList(new Candidate(p, matched, 1.0));
            }
        }

        // Exact modelId match (without platform prefix)
        if (!"auto".equalsIgnoreCase(req)) {
            List<Candidate> exact = new ArrayList<>();
            for (RouterStore.ModelInfo m : all) {
                if (m.modelId.equalsIgnoreCase(req) || m.displayName.equalsIgnoreCase(req)) {
                    RouterStore.ProviderInfo p = store.getProvider(m.platform);
                    if (p != null && store.hasUsableAuth(p)) {
                        exact.add(new Candidate(p, m, scoreModel(m, mode, now)));
                    }
                }
            }
            if (!exact.isEmpty()) {
                Collections.sort(exact, (a, b) -> Double.compare(b.score, a.score));
                return exact;
            }
        }

        // Auto routing across all ready models
        List<Candidate> ready = new ArrayList<>();
        List<Candidate> cooledDown = new ArrayList<>();
        for (RouterStore.ModelInfo m : all) {
            RouterStore.ProviderInfo p = store.getProvider(m.platform);
            if (p == null || !store.hasUsableAuth(p)) continue;
            // Skip specialized TTS/audio/image-only models for chat auto-routing
            String lower = (m.modelId + " " + m.displayName).toLowerCase();
            if (lower.contains("tts") || lower.contains("whisper") || lower.contains("embed")) continue;
            RouterStore.ModelMetrics mm = store.getMetrics(m.fullId());
            double sc = scoreModel(m, mode, now);
            // Slight boost for providers where user explicitly configured a key over anonymous keyless
            if (!store.getApiKey(p.id).isEmpty()) sc += 0.08;
            if (mm.cooldownUntilMs > now) {
                cooledDown.add(new Candidate(p, m, sc));
            } else {
                ready.add(new Candidate(p, m, sc));
            }
        }

        Comparator<Candidate> cmp = (a, b) -> Double.compare(b.score, a.score);
        Collections.sort(ready, cmp);
        Collections.sort(cooledDown, cmp);
        ready.addAll(cooledDown);
        return ready;
    }

    private double scoreModel(RouterStore.ModelInfo m, String mode, long now) {
        double intel = 1.0 / (1.0 + Math.max(0, m.intelligenceRank) * 0.04);
        double speed = 1.0 / (1.0 + Math.max(0, m.speedRank) * 0.05);

        RouterStore.ModelMetrics mm = store.getMetrics(m.fullId());
        int total = mm.successCount + mm.errorCount;
        double reliability = total == 0 ? 0.80 : ((double) mm.successCount + 1.0) / ((double) total + 2.0);
        reliability -= Math.min(0.4, mm.rateLimitHits * 0.08);
        if (mm.avgLatencyMs > 0) {
            double latScore = 1.0 / (1.0 + mm.avgLatencyMs / 4000.0);
            speed = (speed + latScore) * 0.5;
        }
        if (mm.cooldownUntilMs > now) {
            reliability -= 0.5;
        }

        if ("fast".equals(mode)) {
            return 0.55 * speed + 0.35 * reliability + 0.10 * intel;
        } else if ("reliable".equals(mode)) {
            return 0.70 * reliability + 0.15 * speed + 0.15 * intel;
        }
        // default: smart
        return 0.55 * intel + 0.35 * reliability + 0.10 * speed;
    }

    public UpstreamResult executeOpenAiNonStream(JSONObject reqBody, String endpointTag) {
        String reqModel = reqBody.optString("model", "auto");
        List<Candidate> candidates = selectCandidates(reqModel);
        UpstreamResult res = new UpstreamResult();
        if (candidates.isEmpty()) {
            res.status = 503;
            res.error = "No ready models available. Add an API key in the dashboard or enable a keyless provider.";
            store.addLog(endpointTag, reqModel, "-", 503, 0, res.error);
            return res;
        }

        int maxTries = 8;
        int tries = 0;
        java.util.Set<String> failedProviders = new java.util.HashSet<>();
        String lastErr = "All upstream candidates failed";
        int lastStatus = 502;
        long totalStart = System.currentTimeMillis();

        for (int i = 0; i < candidates.size() && tries < maxTries; i++) {
            Candidate c = candidates.get(i);
            if (failedProviders.contains(c.provider.id)) continue;

            java.util.Set<String> triedKeys = new java.util.HashSet<>();
            int keyBudget = Math.max(1, store.getApiKeys(c.provider.id).size());
            for (int kAttempt = 0; kAttempt < keyBudget && tries < maxTries; kAttempt++) {
                String apiKey = store.pickNextKey(c.provider.id, triedKeys);
                if (apiKey == null) break;
                if (!apiKey.isEmpty()) triedKeys.add(apiKey);
                tries++;
                long t0 = System.currentTimeMillis();
                try {
                    JSONObject payload = new JSONObject(reqBody.toString());
                    payload.put("model", c.model.modelId);
                    payload.put("stream", false);

                    HttpURLConnection conn = openUpstream(c.provider, "/chat/completions", apiKey);
                    byte[] out = payload.toString().getBytes(StandardCharsets.UTF_8);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(out);
                    }
                    int code = conn.getResponseCode();
                    long dt = System.currentTimeMillis() - t0;
                    InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                    String body = is != null ? RouterStore.readStream(is) : "";

                    if (code >= 200 && code < 300) {
                        store.recordKeySuccess(c.provider.id, apiKey);
                        store.recordSuccess(c.model.fullId(), dt);
                        store.addLog(endpointTag, reqModel, c.model.fullId(), code, dt, "");
                        res.status = code;
                        res.body = body;
                        res.resolvedModel = c.model.fullId();
                        res.latencyMs = dt;
                        return res;
                    } else {
                        lastStatus = code;
                        lastErr = c.model.fullId() + " HTTP " + code + ": " + truncate(body, 160);
                        store.recordKeyFailure(c.provider.id, apiKey, code);
                        if (code == 429 || code == 401 || code == 403) {
                            // Try next key of the SAME provider before failing over!
                            continue;
                        }
                        store.recordFailure(c.model.fullId(), code, lastErr);
                        if (code >= 500) failedProviders.add(c.provider.id);
                        break;
                    }
                } catch (Exception e) {
                    lastStatus = 502;
                    lastErr = c.model.fullId() + " error: " + e.getMessage();
                    store.recordFailure(c.model.fullId(), 0, lastErr);
                    failedProviders.add(c.provider.id);
                    break;
                }
            }
            if (!failedProviders.contains(c.provider.id) && (lastStatus == 429 || lastStatus == 401 || lastStatus == 403)) {
                store.recordFailure(c.model.fullId(), lastStatus, lastErr);
                failedProviders.add(c.provider.id);
            }
        }

        res.status = lastStatus;
        res.error = lastErr;
        res.latencyMs = System.currentTimeMillis() - totalStart;
        store.addLog(endpointTag, reqModel, "failover-exhausted", lastStatus, res.latencyMs, lastErr);
        return res;
    }

    public boolean executeOpenAiStream(JSONObject reqBody, OutputStream clientOut, String endpointTag) {
        String reqModel = reqBody.optString("model", "auto");
        List<Candidate> candidates = selectCandidates(reqModel);
        if (candidates.isEmpty()) return false;

        int maxTries = 8;
        int tries = 0;
        java.util.Set<String> failedProviders = new java.util.HashSet<>();
        for (int i = 0; i < candidates.size() && tries < maxTries; i++) {
            Candidate c = candidates.get(i);
            if (failedProviders.contains(c.provider.id)) continue;

            java.util.Set<String> triedKeys = new java.util.HashSet<>();
            int keyBudget = Math.max(1, store.getApiKeys(c.provider.id).size());
            int lastCode = 0;
            for (int kAttempt = 0; kAttempt < keyBudget && tries < maxTries; kAttempt++) {
                String apiKey = store.pickNextKey(c.provider.id, triedKeys);
                if (apiKey == null) break;
                if (!apiKey.isEmpty()) triedKeys.add(apiKey);
                tries++;
                long t0 = System.currentTimeMillis();
                try {
                    JSONObject payload = new JSONObject(reqBody.toString());
                    payload.put("model", c.model.modelId);
                    payload.put("stream", true);

                    HttpURLConnection conn = openUpstream(c.provider, "/chat/completions", apiKey);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    int code = conn.getResponseCode();
                    lastCode = code;
                    if (code >= 200 && code < 300) {
                        writeSseHeaders(clientOut, c.model.fullId());
                        InputStream is = conn.getInputStream();
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = is.read(buf)) != -1) {
                            clientOut.write(buf, 0, n);
                            clientOut.flush();
                        }
                        is.close();
                        long dt = System.currentTimeMillis() - t0;
                        store.recordKeySuccess(c.provider.id, apiKey);
                        store.recordSuccess(c.model.fullId(), dt);
                        store.addLog(endpointTag, reqModel, c.model.fullId(), 200, dt, "");
                        return true;
                    } else {
                        InputStream es = conn.getErrorStream();
                        String errBody = es != null ? RouterStore.readStream(es) : "";
                        store.recordKeyFailure(c.provider.id, apiKey, code);
                        if (code == 429 || code == 401 || code == 403) continue;
                        store.recordFailure(c.model.fullId(), code, "HTTP " + code + ": " + truncate(errBody, 140));
                        if (code >= 500) failedProviders.add(c.provider.id);
                        break;
                    }
                } catch (Exception e) {
                    store.recordFailure(c.model.fullId(), 0, e.getMessage());
                    failedProviders.add(c.provider.id);
                    break;
                }
            }
            if (lastCode == 429 || lastCode == 401 || lastCode == 403) {
                store.recordFailure(c.model.fullId(), lastCode, "All keys failed HTTP " + lastCode);
                failedProviders.add(c.provider.id);
            }
        }
        store.addLog(endpointTag, reqModel, "stream-failed", 502, 0, "All streaming candidates failed");
        return false;
    }

    // Anthropic /v1/messages -> OpenAI /v1/chat/completions translation
    public JSONObject convertAnthropicToOpenAi(JSONObject anth) throws Exception {
        JSONObject oai = new JSONObject();
        oai.put("model", anth.optString("model", "auto"));
        if (anth.has("max_tokens")) oai.put("max_tokens", anth.optInt("max_tokens", 1024));
        if (anth.has("temperature")) oai.put("temperature", anth.optDouble("temperature", 0.7));
        if (anth.has("stream")) oai.put("stream", anth.optBoolean("stream", false));

        JSONArray outMsgs = new JSONArray();
        if (anth.has("system")) {
            Object sys = anth.get("system");
            String sysText = extractAnthropicText(sys);
            if (!sysText.isEmpty()) {
                JSONObject sm = new JSONObject();
                sm.put("role", "system");
                sm.put("content", sysText);
                outMsgs.put(sm);
            }
        }

        JSONArray inMsgs = anth.optJSONArray("messages");
        if (inMsgs != null) {
            for (int i = 0; i < inMsgs.length(); i++) {
                JSONObject m = inMsgs.getJSONObject(i);
                JSONObject om = new JSONObject();
                om.put("role", m.optString("role", "user"));
                om.put("content", extractAnthropicText(m.opt("content")));
                outMsgs.put(om);
            }
        }
        oai.put("messages", outMsgs);
        return oai;
    }

    private String extractAnthropicText(Object content) {
        if (content == null) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            JSONArray arr = (JSONArray) content;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject blk = arr.optJSONObject(i);
                if (blk != null && "text".equals(blk.optString("type"))) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(blk.optString("text", ""));
                }
            }
            return sb.toString();
        }
        return content.toString();
    }

    public JSONObject convertOpenAiToAnthropic(String oaiBody, String resolvedModel) throws Exception {
        JSONObject oai = new JSONObject(oaiBody);
        String text = "";
        String stopReason = "end_turn";
        JSONArray choices = oai.optJSONArray("choices");
        if (choices != null && choices.length() > 0) {
            JSONObject ch = choices.getJSONObject(0);
            JSONObject msg = ch.optJSONObject("message");
            if (msg != null) text = msg.optString("content", "");
            String fr = ch.optString("finish_reason", "stop");
            if ("length".equals(fr)) stopReason = "max_tokens";
        }
        JSONObject usage = oai.optJSONObject("usage");
        int inTok = usage != null ? usage.optInt("prompt_tokens", 0) : 0;
        int outTok = usage != null ? usage.optInt("completion_tokens", 0) : 0;

        JSONObject anth = new JSONObject();
        anth.put("id", "msg_" + System.currentTimeMillis());
        anth.put("type", "message");
        anth.put("role", "assistant");
        anth.put("model", resolvedModel != null ? resolvedModel : oai.optString("model", "auto"));
        JSONArray content = new JSONArray();
        JSONObject blk = new JSONObject();
        blk.put("type", "text");
        blk.put("text", text);
        content.put(blk);
        anth.put("content", content);
        anth.put("stop_reason", stopReason);
        anth.put("stop_sequence", JSONObject.NULL);
        JSONObject u = new JSONObject();
        u.put("input_tokens", inTok);
        u.put("output_tokens", outTok);
        anth.put("usage", u);
        return anth;
    }

    public boolean executeAnthropicStream(JSONObject anthReq, OutputStream clientOut) {
        try {
            JSONObject oaiReq = convertAnthropicToOpenAi(anthReq, true);
            String reqModel = oaiReq.optString("model", "auto");
            List<Candidate> candidates = selectCandidates(reqModel);
            if (candidates.isEmpty()) return false;

            int maxTries = Math.min(5, candidates.size());
            for (int i = 0; i < maxTries; i++) {
                Candidate c = candidates.get(i);
                long t0 = System.currentTimeMillis();
                try {
                    JSONObject payload = new JSONObject(oaiReq.toString());
                    payload.put("model", c.model.modelId);
                    payload.put("stream", true);

                    HttpURLConnection conn = openUpstream(c.provider, "/chat/completions");
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    int code = conn.getResponseCode();
                    if (code >= 200 && code < 300) {
                        writeSseHeaders(clientOut, c.model.fullId());
                        String msgId = "msg_" + System.currentTimeMillis();
                        sendAnthropicEvent(clientOut, "message_start",
                                "{\"type\":\"message_start\",\"message\":{\"id\":\"" + msgId + "\",\"type\":\"message\",\"role\":\"assistant\",\"model\":" + JSONObject.quote(c.model.fullId()) + ",\"content\":[],\"stop_reason\":null,\"usage\":{\"input_tokens\":0,\"output_tokens\":0}}}");
                        sendAnthropicEvent(clientOut, "content_block_start",
                                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");

                        BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (!line.startsWith("data:")) continue;
                            String d = line.substring(5).trim();
                            if (d.isEmpty() || "[DONE]".equals(d)) break;
                            try {
                                JSONObject chunk = new JSONObject(d);
                                JSONArray chs = chunk.optJSONArray("choices");
                                if (chs != null && chs.length() > 0) {
                                    JSONObject delta = chs.getJSONObject(0).optJSONObject("delta");
                                    if (delta != null && delta.has("content") && !delta.isNull("content")) {
                                        String txt = delta.optString("content", "");
                                        if (!txt.isEmpty()) {
                                            sendAnthropicEvent(clientOut, "content_block_delta",
                                                    "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":" + JSONObject.quote(txt) + "}}");
                                        }
                                    }
                                }
                            } catch (Exception ignored) {}
                        }
                        br.close();
                        sendAnthropicEvent(clientOut, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
                        sendAnthropicEvent(clientOut, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":0}}");
                        sendAnthropicEvent(clientOut, "message_stop", "{\"type\":\"message_stop\"}");

                        long dt = System.currentTimeMillis() - t0;
                        store.recordSuccess(c.model.fullId(), dt);
                        store.addLog("/v1/messages", reqModel, c.model.fullId(), 200, dt, "");
                        return true;
                    } else {
                        InputStream es = conn.getErrorStream();
                        String errBody = es != null ? RouterStore.readStream(es) : "";
                        store.recordFailure(c.model.fullId(), code, "HTTP " + code + ": " + truncate(errBody, 140));
                    }
                } catch (Exception e) {
                    store.recordFailure(c.model.fullId(), 0, e.getMessage());
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private JSONObject convertAnthropicToOpenAi(JSONObject anth, boolean forceStream) throws Exception {
        JSONObject oai = convertAnthropicToOpenAi(anth);
        oai.put("stream", forceStream);
        return oai;
    }

    public JSONObject testProviderKey(String platform) {
        JSONObject out = new JSONObject();
        try {
            RouterStore.ProviderInfo p = store.getProvider(platform);
            if (p == null) {
                out.put("ok", false);
                out.put("message", "Unknown provider: " + platform);
                return out;
            }
            // Pick first model of this provider
            String modelId = null;
            for (RouterStore.ModelInfo m : store.getModels()) {
                if (m.platform.equals(platform)) {
                    modelId = m.modelId;
                    break;
                }
            }
            if (modelId == null) {
                // Fallback: GET /models
                HttpURLConnection conn = (HttpURLConnection) new URL(p.baseUrl + "/models").openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                String k = store.getApiKey(p.id);
                if (!k.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + k);
                int code = conn.getResponseCode();
                out.put("ok", code >= 200 && code < 300);
                out.put("status", code);
                out.put("message", code >= 200 && code < 300 ? "OK (GET /models)" : "HTTP " + code);
                return out;
            }

            JSONObject req = new JSONObject();
            req.put("model", p.id + ":" + modelId);
            req.put("max_tokens", 16);
            JSONArray msgs = new JSONArray();
            JSONObject um = new JSONObject();
            um.put("role", "user");
            um.put("content", "Say OK");
            msgs.put(um);
            req.put("messages", msgs);

            UpstreamResult r = executeOpenAiNonStream(req, "/admin/test-key");
            out.put("ok", r.status >= 200 && r.status < 300);
            out.put("status", r.status);
            out.put("latencyMs", r.latencyMs);
            out.put("model", p.id + ":" + modelId);
            out.put("message", r.status >= 200 && r.status < 300 ? ("OK (" + r.latencyMs + " ms)") : r.error);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("message", e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    private HttpURLConnection openUpstream(RouterStore.ProviderInfo p, String path) throws Exception {
        return openUpstream(p, path, store.pickNextKey(p.id, null));
    }

    private HttpURLConnection openUpstream(RouterStore.ProviderInfo p, String path, String key) throws Exception {
        String url = p.baseUrl + path;
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "application/json, text/event-stream");
        conn.setRequestProperty("User-Agent", "FreeLLMLAN/1.0");
        if (key != null && !key.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + key);
        } else if (p.defaultKey != null && !p.defaultKey.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + p.defaultKey);
        }
        return conn;
    }

    private static void writeSseHeaders(OutputStream os, String resolvedModel) throws Exception {
        String hdr = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/event-stream; charset=utf-8\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "X-FreeLLM-Model: " + resolvedModel + "\r\n\r\n";
        os.write(hdr.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static void sendAnthropicEvent(OutputStream os, String event, String data) throws Exception {
        String msg = "event: " + event + "\ndata: " + data + "\n\n";
        os.write(msg.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }
}
