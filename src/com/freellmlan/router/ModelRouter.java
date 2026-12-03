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

    private static boolean hasTools(JSONObject reqBody) {
        if (reqBody == null) return false;
        JSONArray tools = reqBody.optJSONArray("tools");
        return tools != null && tools.length() > 0;
    }

    public List<Candidate> selectCandidates(String requestedModel) {
        return selectCandidates(requestedModel, false);
    }

    public List<Candidate> selectCandidates(String requestedModel, boolean needsTools) {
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
            // Prioritize providers with user-configured keys or custom endpoints over anonymous keyless pools
            boolean hasUserKey = !store.getApiKey(p.id).isEmpty() || p.custom;
            if (hasUserKey) sc += needsTools ? 0.60 : 0.35;
            if (needsTools && !m.supportsTools) sc -= 0.50;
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
        List<Candidate> candidates = selectCandidates(reqModel, hasTools(reqBody));
        UpstreamResult res = new UpstreamResult();
        if (candidates.isEmpty()) {
            res.status = 503;
            res.error = "No ready models available. Add an API key in the dashboard or enable a keyless provider.";
            store.addLog(endpointTag, reqModel, "-", 503, 0, res.error);
            return res;
        }

        int maxTries = 12;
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
        List<Candidate> candidates = selectCandidates(reqModel, hasTools(reqBody));
        if (candidates.isEmpty()) return false;

        int maxTries = 12;
        int tries = 0;
        java.util.Set<String> failedProviders = new java.util.HashSet<>();
        long totalStart = System.currentTimeMillis();
        int lastStatus = 502;
        String lastErr = "All streaming candidates failed";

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
                        lastStatus = code;
                        lastErr = c.model.fullId() + " HTTP " + code + ": " + truncate(errBody, 140);
                        store.recordKeyFailure(c.provider.id, apiKey, code);
                        if (code == 429 || code == 401 || code == 403) continue;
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
            if (lastCode == 429 || lastCode == 401 || lastCode == 403) {
                store.recordFailure(c.model.fullId(), lastCode, lastErr);
                failedProviders.add(c.provider.id);
            }
        }
        long totalDt = System.currentTimeMillis() - totalStart;
        store.addLog(endpointTag, reqModel, "stream-failed", lastStatus, totalDt, lastErr);
        return false;
    }

    // Anthropic /v1/messages -> OpenAI /v1/chat/completions translation (with full tool_use / tool_result)
    public JSONObject convertAnthropicToOpenAi(JSONObject anth) throws Exception {
        JSONObject oai = new JSONObject();
        oai.put("model", anth.optString("model", "auto"));
        if (anth.has("max_tokens")) oai.put("max_tokens", anth.optInt("max_tokens", 2048));
        if (anth.has("temperature") && !anth.isNull("temperature")) oai.put("temperature", anth.optDouble("temperature", 0.7));
        if (anth.has("top_p") && !anth.isNull("top_p")) oai.put("top_p", anth.optDouble("top_p", 1.0));
        if (anth.has("stop_sequences")) oai.put("stop", anth.optJSONArray("stop_sequences"));
        if (anth.has("stream")) oai.put("stream", anth.optBoolean("stream", false));

        JSONArray outMsgs = new JSONArray();
        if (anth.has("system") && !anth.isNull("system")) {
            String sysText = extractAnthropicText(anth.get("system"));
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
                String role = m.optString("role", "user");
                Object contentObj = m.opt("content");
                if (contentObj instanceof JSONArray) {
                    JSONArray arr = (JSONArray) contentObj;
                    StringBuilder textBuf = new StringBuilder();
                    JSONArray toolCalls = new JSONArray();
                    List<JSONObject> toolResults = new ArrayList<>();

                    for (int j = 0; j < arr.length(); j++) {
                        JSONObject blk = arr.optJSONObject(j);
                        if (blk == null) continue;
                        String btype = blk.optString("type", "");
                        if ("text".equals(btype)) {
                            if (textBuf.length() > 0) textBuf.append("\n");
                            textBuf.append(blk.optString("text", ""));
                        } else if ("tool_use".equals(btype)) {
                            JSONObject tc = new JSONObject();
                            tc.put("id", blk.optString("id", "toolu_" + i + "_" + j));
                            tc.put("type", "function");
                            JSONObject fn = new JSONObject();
                            fn.put("name", blk.optString("name", ""));
                            Object inp = blk.opt("input");
                            fn.put("arguments", inp != null ? inp.toString() : "{}");
                            tc.put("function", fn);
                            toolCalls.put(tc);
                        } else if ("tool_result".equals(btype)) {
                            JSONObject tm = new JSONObject();
                            tm.put("role", "tool");
                            tm.put("tool_call_id", blk.optString("tool_use_id", ""));
                            tm.put("content", extractAnthropicText(blk.opt("content")));
                            toolResults.add(tm);
                        }
                    }

                    if (textBuf.length() > 0 || toolCalls.length() > 0) {
                        JSONObject om = new JSONObject();
                        om.put("role", role);
                        om.put("content", textBuf.length() > 0 ? textBuf.toString() : JSONObject.NULL);
                        if (toolCalls.length() > 0) om.put("tool_calls", toolCalls);
                        outMsgs.put(om);
                    }
                    for (JSONObject tr : toolResults) {
                        outMsgs.put(tr);
                    }
                } else {
                    JSONObject om = new JSONObject();
                    om.put("role", role);
                    om.put("content", extractAnthropicText(contentObj));
                    outMsgs.put(om);
                }
            }
        }
        oai.put("messages", outMsgs);

        JSONArray inTools = anth.optJSONArray("tools");
        if (inTools != null && inTools.length() > 0) {
            JSONArray outTools = new JSONArray();
            for (int i = 0; i < inTools.length(); i++) {
                JSONObject tl = inTools.optJSONObject(i);
                if (tl == null) continue;
                String name = tl.optString("name", "");
                if (name.isEmpty()) continue;
                JSONObject fn = new JSONObject();
                fn.put("name", name);
                if (tl.has("description")) fn.put("description", tl.optString("description", ""));
                if (tl.has("input_schema")) fn.put("parameters", tl.opt("input_schema"));
                else if (tl.has("parameters")) fn.put("parameters", tl.opt("parameters"));
                JSONObject wrapped = new JSONObject();
                wrapped.put("type", "function");
                wrapped.put("function", fn);
                outTools.put(wrapped);
            }
            if (outTools.length() > 0) oai.put("tools", outTools);
        }

        JSONObject tcObj = anth.optJSONObject("tool_choice");
        if (tcObj != null) {
            String tct = tcObj.optString("type", "");
            if ("auto".equals(tct)) oai.put("tool_choice", "auto");
            else if ("any".equals(tct)) oai.put("tool_choice", "required");
            else if ("none".equals(tct)) oai.put("tool_choice", "none");
            else if ("tool".equals(tct) && tcObj.has("name")) {
                oai.put("tool_choice", new JSONObject()
                        .put("type", "function")
                        .put("function", new JSONObject().put("name", tcObj.optString("name"))));
            }
        }
        return oai;
    }

    private String extractAnthropicText(Object content) {
        if (content == null || content == JSONObject.NULL) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            JSONArray arr = (JSONArray) content;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                Object el = arr.opt(i);
                if (el instanceof String) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append((String) el);
                } else if (el instanceof JSONObject) {
                    JSONObject blk = (JSONObject) el;
                    if ("text".equals(blk.optString("type")) || blk.has("text")) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(blk.optString("text", ""));
                    }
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
        JSONArray content = new JSONArray();
        boolean hasTools = false;

        JSONArray choices = oai.optJSONArray("choices");
        if (choices != null && choices.length() > 0) {
            JSONObject ch = choices.getJSONObject(0);
            JSONObject msg = ch.optJSONObject("message");
            if (msg != null) {
                text = msg.isNull("content") ? "" : msg.optString("content", "");
                JSONArray tcs = msg.optJSONArray("tool_calls");
                if (!text.isEmpty() || tcs == null || tcs.length() == 0) {
                    JSONObject blk = new JSONObject();
                    blk.put("type", "text");
                    blk.put("text", text);
                    content.put(blk);
                }
                if (tcs != null && tcs.length() > 0) {
                    hasTools = true;
                    for (int i = 0; i < tcs.length(); i++) {
                        JSONObject tc = tcs.optJSONObject(i);
                        if (tc == null) continue;
                        JSONObject fn = tc.optJSONObject("function");
                        String argsStr = fn != null ? fn.optString("arguments", "{}") : "{}";
                        JSONObject parsedInput;
                        try {
                            parsedInput = new JSONObject(argsStr);
                        } catch (Exception e) {
                            parsedInput = new JSONObject();
                        }
                        JSONObject tu = new JSONObject();
                        tu.put("type", "tool_use");
                        tu.put("id", tc.optString("id", "toolu_" + System.currentTimeMillis() + "_" + i));
                        tu.put("name", fn != null ? fn.optString("name", "") : "");
                        tu.put("input", parsedInput);
                        content.put(tu);
                    }
                }
            }
            String fr = ch.optString("finish_reason", "stop");
            if (hasTools || "tool_calls".equals(fr)) stopReason = "tool_use";
            else if ("length".equals(fr)) stopReason = "max_tokens";
        }
        JSONObject usage = oai.optJSONObject("usage");
        int inTok = usage != null ? usage.optInt("prompt_tokens", 0) : 0;
        int outTok = usage != null ? usage.optInt("completion_tokens", 0) : 0;

        JSONObject anth = new JSONObject();
        anth.put("id", "msg_" + System.currentTimeMillis());
        anth.put("type", "message");
        anth.put("role", "assistant");
        anth.put("model", resolvedModel != null ? resolvedModel : oai.optString("model", "auto"));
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
            List<Candidate> candidates = selectCandidates(reqModel, hasTools(oaiReq));
            if (candidates.isEmpty()) return false;

            int maxTries = 12;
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
                        JSONObject payload = new JSONObject(oaiReq.toString());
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
                            String msgId = "msg_" + System.currentTimeMillis();
                            sendAnthropicEvent(clientOut, "message_start",
                                    "{\"type\":\"message_start\",\"message\":{\"id\":\"" + msgId + "\",\"type\":\"message\",\"role\":\"assistant\",\"model\":" + JSONObject.quote(c.model.fullId()) + ",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":0,\"output_tokens\":0}}}");

                            int nextBlockIdx = 0;
                            boolean textOpen = false;
                            int textBlockIdx = -1;
                            java.util.Map<Integer, Integer> tcBlockIdx = new java.util.LinkedHashMap<>();

                            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                            String line;
                            while ((line = br.readLine()) != null) {
                                if (!line.startsWith("data:")) continue;
                                String d = line.substring(5).trim();
                                if (d.isEmpty() || "[DONE]".equals(d)) break;
                                try {
                                    JSONObject chunk = new JSONObject(d);
                                    JSONArray chs = chunk.optJSONArray("choices");
                                    if (chs == null || chs.length() == 0) continue;
                                    JSONObject delta = chs.getJSONObject(0).optJSONObject("delta");
                                    if (delta == null) continue;

                                    if (delta.has("content") && !delta.isNull("content")) {
                                        String txt = delta.optString("content", "");
                                        if (!txt.isEmpty()) {
                                            if (!textOpen) {
                                                textOpen = true;
                                                textBlockIdx = nextBlockIdx++;
                                                sendAnthropicEvent(clientOut, "content_block_start",
                                                        "{\"type\":\"content_block_start\",\"index\":" + textBlockIdx + ",\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
                                            }
                                            sendAnthropicEvent(clientOut, "content_block_delta",
                                                    "{\"type\":\"content_block_delta\",\"index\":" + textBlockIdx + ",\"delta\":{\"type\":\"text_delta\",\"text\":" + JSONObject.quote(txt) + "}}");
                                        }
                                    }

                                    JSONArray tcs = delta.optJSONArray("tool_calls");
                                    if (tcs != null) {
                                        if (textOpen) {
                                            sendAnthropicEvent(clientOut, "content_block_stop",
                                                    "{\"type\":\"content_block_stop\",\"index\":" + textBlockIdx + "}");
                                            textOpen = false;
                                        }
                                        for (int ti = 0; ti < tcs.length(); ti++) {
                                            JSONObject tc = tcs.optJSONObject(ti);
                                            if (tc == null) continue;
                                            int idx = tc.optInt("index", ti);
                                            JSONObject fn = tc.optJSONObject("function");
                                            if (!tcBlockIdx.containsKey(idx)) {
                                                int bIdx = nextBlockIdx++;
                                                tcBlockIdx.put(idx, bIdx);
                                                String tuId = tc.optString("id", "toolu_" + System.currentTimeMillis() + "_" + idx);
                                                String tuName = fn != null ? fn.optString("name", "") : "";
                                                JSONObject startEvt = new JSONObject()
                                                        .put("type", "content_block_start")
                                                        .put("index", bIdx)
                                                        .put("content_block", new JSONObject()
                                                                .put("type", "tool_use")
                                                                .put("id", tuId)
                                                                .put("name", tuName)
                                                                .put("input", new JSONObject()));
                                                sendAnthropicEvent(clientOut, "content_block_start", startEvt.toString());
                                            }
                                            if (fn != null && fn.has("arguments") && !fn.isNull("arguments")) {
                                                String partial = fn.optString("arguments", "");
                                                if (!partial.isEmpty()) {
                                                    JSONObject deltaEvt = new JSONObject()
                                                            .put("type", "content_block_delta")
                                                            .put("index", tcBlockIdx.get(idx))
                                                            .put("delta", new JSONObject()
                                                                    .put("type", "input_json_delta")
                                                                    .put("partial_json", partial));
                                                    sendAnthropicEvent(clientOut, "content_block_delta", deltaEvt.toString());
                                                }
                                            }
                                        }
                                    }
                                } catch (Exception ignored) {}
                            }
                            br.close();

                            if (textOpen) {
                                sendAnthropicEvent(clientOut, "content_block_stop",
                                        "{\"type\":\"content_block_stop\",\"index\":" + textBlockIdx + "}");
                            }
                            for (Integer bIdx : tcBlockIdx.values()) {
                                sendAnthropicEvent(clientOut, "content_block_stop",
                                        "{\"type\":\"content_block_stop\",\"index\":" + bIdx + "}");
                            }
                            String stopReason = tcBlockIdx.isEmpty() ? "end_turn" : "tool_use";
                            sendAnthropicEvent(clientOut, "message_delta",
                                    "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"" + stopReason + "\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":0}}");
                            sendAnthropicEvent(clientOut, "message_stop", "{\"type\":\"message_stop\"}");

                            long dt = System.currentTimeMillis() - t0;
                            store.recordKeySuccess(c.provider.id, apiKey);
                            store.recordSuccess(c.model.fullId(), dt);
                            store.addLog("/v1/messages", reqModel, c.model.fullId(), 200, dt, "");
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
                if (!failedProviders.contains(c.provider.id) && (lastCode == 429 || lastCode == 401 || lastCode == 403)) {
                    store.recordFailure(c.model.fullId(), lastCode, "HTTP " + lastCode);
                    failedProviders.add(c.provider.id);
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

    // ==================== OpenAI Responses API (/v1/responses) ====================

    public JSONObject convertResponsesToOpenAi(JSONObject respReq) throws Exception {
        JSONObject oai = new JSONObject();
        oai.put("model", respReq.optString("model", "auto"));
        if (respReq.has("max_output_tokens") && !respReq.isNull("max_output_tokens")) {
            oai.put("max_tokens", respReq.optInt("max_output_tokens", 2048));
        } else if (respReq.has("max_tokens") && !respReq.isNull("max_tokens")) {
            oai.put("max_tokens", respReq.optInt("max_tokens", 2048));
        }
        if (respReq.has("temperature") && !respReq.isNull("temperature")) {
            oai.put("temperature", respReq.optDouble("temperature", 1.0));
        }
        if (respReq.has("top_p") && !respReq.isNull("top_p")) {
            oai.put("top_p", respReq.optDouble("top_p", 1.0));
        }
        oai.put("stream", respReq.optBoolean("stream", false));

        JSONArray outMsgs = new JSONArray();
        String instructions = respReq.optString("instructions", "").trim();
        if (!instructions.isEmpty()) {
            JSONObject sm = new JSONObject();
            sm.put("role", "system");
            sm.put("content", instructions);
            outMsgs.put(sm);
        }

        Object input = respReq.opt("input");
        if (input instanceof String) {
            JSONObject um = new JSONObject();
            um.put("role", "user");
            um.put("content", (String) input);
            outMsgs.put(um);
        } else if (input instanceof JSONArray) {
            JSONArray arr = (JSONArray) input;
            for (int i = 0; i < arr.length(); i++) {
                Object itemObj = arr.opt(i);
                if (itemObj instanceof String) {
                    JSONObject um = new JSONObject();
                    um.put("role", "user");
                    um.put("content", (String) itemObj);
                    outMsgs.put(um);
                    continue;
                }
                if (!(itemObj instanceof JSONObject)) continue;
                JSONObject item = (JSONObject) itemObj;
                String type = item.optString("type", "message");

                if ("function_call".equals(type)) {
                    String callId = item.optString("call_id", item.optString("id", "call_" + i));
                    String name = item.optString("name", "");
                    String args = item.optString("arguments", "{}");
                    JSONObject tc = new JSONObject();
                    tc.put("id", callId);
                    tc.put("type", "function");
                    JSONObject fn = new JSONObject();
                    fn.put("name", name);
                    fn.put("arguments", args);
                    tc.put("function", fn);

                    // Append to previous assistant message if it already has tool_calls
                    if (outMsgs.length() > 0 && "assistant".equals(outMsgs.getJSONObject(outMsgs.length() - 1).optString("role"))) {
                        JSONObject prev = outMsgs.getJSONObject(outMsgs.length() - 1);
                        JSONArray tcs = prev.optJSONArray("tool_calls");
                        if (tcs == null) {
                            tcs = new JSONArray();
                            prev.put("tool_calls", tcs);
                        }
                        tcs.put(tc);
                    } else {
                        JSONObject am = new JSONObject();
                        am.put("role", "assistant");
                        am.put("content", JSONObject.NULL);
                        JSONArray tcs = new JSONArray();
                        tcs.put(tc);
                        am.put("tool_calls", tcs);
                        outMsgs.put(am);
                    }
                } else if ("function_call_output".equals(type)) {
                    JSONObject tm = new JSONObject();
                    tm.put("role", "tool");
                    tm.put("tool_call_id", item.optString("call_id", ""));
                    Object outVal = item.opt("output");
                    tm.put("content", outVal instanceof String ? (String) outVal : String.valueOf(outVal));
                    outMsgs.put(tm);
                } else if ("message".equals(type) || item.has("role")) {
                    String role = item.optString("role", "user");
                    if ("developer".equals(role)) role = "system";
                    String txt = extractResponsesContent(item.opt("content"));
                    JSONObject mm = new JSONObject();
                    mm.put("role", role);
                    mm.put("content", txt);
                    outMsgs.put(mm);
                }
            }
        }
        oai.put("messages", outMsgs);

        // Translate tools: Responses API {type:"function", name, description, parameters} -> Chat Completions
        JSONArray inTools = respReq.optJSONArray("tools");
        if (inTools != null && inTools.length() > 0) {
            JSONArray outTools = new JSONArray();
            for (int i = 0; i < inTools.length(); i++) {
                JSONObject tl = inTools.optJSONObject(i);
                if (tl == null) continue;
                String ttype = tl.optString("type", "");
                if ("function".equals(ttype)) {
                    if (tl.has("function")) {
                        outTools.put(tl);
                    } else {
                        JSONObject wrapped = new JSONObject();
                        wrapped.put("type", "function");
                        JSONObject fn = new JSONObject();
                        fn.put("name", tl.optString("name", ""));
                        if (tl.has("description")) fn.put("description", tl.optString("description", ""));
                        if (tl.has("parameters")) fn.put("parameters", tl.opt("parameters"));
                        wrapped.put("function", fn);
                        outTools.put(wrapped);
                    }
                }
            }
            if (outTools.length() > 0) oai.put("tools", outTools);
        }

        if (respReq.has("tool_choice") && !respReq.isNull("tool_choice")) {
            Object tc = respReq.opt("tool_choice");
            if (tc instanceof String) {
                oai.put("tool_choice", tc);
            } else if (tc instanceof JSONObject) {
                JSONObject tco = (JSONObject) tc;
                if ("function".equals(tco.optString("type")) && tco.has("name")) {
                    JSONObject mapped = new JSONObject();
                    mapped.put("type", "function");
                    JSONObject fn = new JSONObject();
                    fn.put("name", tco.optString("name"));
                    mapped.put("function", fn);
                    oai.put("tool_choice", mapped);
                }
            }
        }
        return oai;
    }

    private String extractResponsesContent(Object content) {
        if (content == null) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            JSONArray arr = (JSONArray) content;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                Object el = arr.opt(i);
                if (el instanceof String) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append((String) el);
                } else if (el instanceof JSONObject) {
                    JSONObject blk = (JSONObject) el;
                    String t = blk.optString("type", "");
                    if ("input_text".equals(t) || "output_text".equals(t) || "text".equals(t) || blk.has("text")) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(blk.optString("text", ""));
                    }
                }
            }
            return sb.toString();
        }
        return content.toString();
    }

    public JSONObject convertOpenAiToResponses(String oaiBody, String resolvedModel) throws Exception {
        JSONObject oai = new JSONObject(oaiBody);
        long nowSec = System.currentTimeMillis() / 1000L;
        String respId = "resp_" + System.currentTimeMillis();
        String modelName = resolvedModel != null ? resolvedModel : oai.optString("model", "auto");

        JSONArray output = new JSONArray();
        StringBuilder fullText = new StringBuilder();
        JSONArray choices = oai.optJSONArray("choices");
        if (choices != null && choices.length() > 0) {
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            if (msg != null) {
                String text = msg.isNull("content") ? "" : msg.optString("content", "");
                if (!text.isEmpty() || !msg.has("tool_calls")) {
                    fullText.append(text);
                    JSONObject msgItem = new JSONObject();
                    msgItem.put("id", "msg_" + System.currentTimeMillis());
                    msgItem.put("type", "message");
                    msgItem.put("status", "completed");
                    msgItem.put("role", "assistant");
                    JSONArray contentArr = new JSONArray();
                    JSONObject part = new JSONObject();
                    part.put("type", "output_text");
                    part.put("text", text);
                    part.put("annotations", new JSONArray());
                    contentArr.put(part);
                    msgItem.put("content", contentArr);
                    output.put(msgItem);
                }
                JSONArray tcs = msg.optJSONArray("tool_calls");
                if (tcs != null) {
                    for (int i = 0; i < tcs.length(); i++) {
                        JSONObject tc = tcs.optJSONObject(i);
                        if (tc == null) continue;
                        JSONObject fn = tc.optJSONObject("function");
                        JSONObject fcItem = new JSONObject();
                        fcItem.put("id", "fc_" + System.currentTimeMillis() + "_" + i);
                        fcItem.put("type", "function_call");
                        fcItem.put("status", "completed");
                        fcItem.put("call_id", tc.optString("id", "call_" + i));
                        fcItem.put("name", fn != null ? fn.optString("name", "") : "");
                        fcItem.put("arguments", fn != null ? fn.optString("arguments", "{}") : "{}");
                        output.put(fcItem);
                    }
                }
            }
        }

        JSONObject usage = oai.optJSONObject("usage");
        int inTok = usage != null ? usage.optInt("prompt_tokens", 0) : 0;
        int outTok = usage != null ? usage.optInt("completion_tokens", 0) : 0;
        JSONObject u = new JSONObject();
        u.put("input_tokens", inTok);
        u.put("output_tokens", outTok);
        u.put("total_tokens", inTok + outTok);

        JSONObject resp = new JSONObject();
        resp.put("id", respId);
        resp.put("object", "response");
        resp.put("created_at", nowSec);
        resp.put("status", "completed");
        resp.put("error", JSONObject.NULL);
        resp.put("model", modelName);
        resp.put("output", output);
        resp.put("output_text", fullText.toString());
        resp.put("usage", u);
        return resp;
    }

    public boolean executeResponsesStream(JSONObject respReq, OutputStream clientOut) {
        try {
            JSONObject oaiReq = convertResponsesToOpenAi(respReq);
            String reqModel = oaiReq.optString("model", "auto");
            List<Candidate> candidates = selectCandidates(reqModel, hasTools(oaiReq));
            if (candidates.isEmpty()) return false;

            int maxTries = 12;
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
                        JSONObject payload = new JSONObject(oaiReq.toString());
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
                            long nowSec = System.currentTimeMillis() / 1000L;
                            String respId = "resp_" + System.currentTimeMillis();
                            String msgId = "msg_" + System.currentTimeMillis();
                            String modelName = c.model.fullId();

                            JSONObject baseResp = new JSONObject();
                            baseResp.put("id", respId);
                            baseResp.put("object", "response");
                            baseResp.put("created_at", nowSec);
                            baseResp.put("status", "in_progress");
                            baseResp.put("error", JSONObject.NULL);
                            baseResp.put("model", modelName);
                            baseResp.put("output", new JSONArray());

                            sendSseEvent(clientOut, "response.created", new JSONObject().put("type", "response.created").put("response", baseResp));
                            sendSseEvent(clientOut, "response.in_progress", new JSONObject().put("type", "response.in_progress").put("response", baseResp));

                            boolean textStarted = false;
                            int nextOutputIndex = 0;
                            int textOutputIndex = 0;
                            StringBuilder fullText = new StringBuilder();

                            // Track streamed tool calls by delta index
                            java.util.Map<Integer, String> tcItemIds = new java.util.LinkedHashMap<>();
                            java.util.Map<Integer, Integer> tcOutIdx = new java.util.LinkedHashMap<>();
                            java.util.Map<Integer, String> tcCallIds = new java.util.LinkedHashMap<>();
                            java.util.Map<Integer, String> tcNames = new java.util.LinkedHashMap<>();
                            java.util.Map<Integer, StringBuilder> tcArgs = new java.util.LinkedHashMap<>();

                            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                            String line;
                            while ((line = br.readLine()) != null) {
                                if (!line.startsWith("data:")) continue;
                                String d = line.substring(5).trim();
                                if (d.isEmpty() || "[DONE]".equals(d)) break;
                                try {
                                    JSONObject chunk = new JSONObject(d);
                                    JSONArray chs = chunk.optJSONArray("choices");
                                    if (chs == null || chs.length() == 0) continue;
                                    JSONObject delta = chs.getJSONObject(0).optJSONObject("delta");
                                    if (delta == null) continue;

                                    if (delta.has("content") && !delta.isNull("content")) {
                                        String txt = delta.optString("content", "");
                                        if (!txt.isEmpty()) {
                                            if (!textStarted) {
                                                textStarted = true;
                                                textOutputIndex = nextOutputIndex++;
                                                JSONObject msgItem = new JSONObject()
                                                        .put("id", msgId).put("type", "message")
                                                        .put("status", "in_progress").put("role", "assistant")
                                                        .put("content", new JSONArray());
                                                sendSseEvent(clientOut, "response.output_item.added", new JSONObject()
                                                        .put("type", "response.output_item.added")
                                                        .put("output_index", textOutputIndex)
                                                        .put("item", msgItem));
                                                JSONObject part = new JSONObject()
                                                        .put("type", "output_text").put("text", "").put("annotations", new JSONArray());
                                                sendSseEvent(clientOut, "response.content_part.added", new JSONObject()
                                                        .put("type", "response.content_part.added")
                                                        .put("item_id", msgId).put("output_index", textOutputIndex)
                                                        .put("content_index", 0).put("part", part));
                                            }
                                            fullText.append(txt);
                                            sendSseEvent(clientOut, "response.output_text.delta", new JSONObject()
                                                    .put("type", "response.output_text.delta")
                                                    .put("item_id", msgId).put("output_index", textOutputIndex)
                                                    .put("content_index", 0).put("delta", txt));
                                        }
                                    }

                                    JSONArray tcs = delta.optJSONArray("tool_calls");
                                    if (tcs != null) {
                                        for (int ti = 0; ti < tcs.length(); ti++) {
                                            JSONObject tc = tcs.optJSONObject(ti);
                                            if (tc == null) continue;
                                            int idx = tc.optInt("index", ti);
                                            JSONObject fn = tc.optJSONObject("function");
                                            if (!tcItemIds.containsKey(idx)) {
                                                String itemId = "fc_" + System.currentTimeMillis() + "_" + idx;
                                                String callId = tc.optString("id", "call_" + idx);
                                                String fname = fn != null ? fn.optString("name", "") : "";
                                                int outIdx = nextOutputIndex++;
                                                tcItemIds.put(idx, itemId);
                                                tcOutIdx.put(idx, outIdx);
                                                tcCallIds.put(idx, callId);
                                                tcNames.put(idx, fname);
                                                tcArgs.put(idx, new StringBuilder());
                                                JSONObject fcItem = new JSONObject()
                                                        .put("id", itemId).put("type", "function_call")
                                                        .put("status", "in_progress").put("call_id", callId)
                                                        .put("name", fname).put("arguments", "");
                                                sendSseEvent(clientOut, "response.output_item.added", new JSONObject()
                                                        .put("type", "response.output_item.added")
                                                        .put("output_index", outIdx).put("item", fcItem));
                                            } else if (fn != null && !fn.optString("name", "").isEmpty() && tcNames.get(idx).isEmpty()) {
                                                tcNames.put(idx, fn.optString("name", ""));
                                            }
                                            if (fn != null && fn.has("arguments") && !fn.isNull("arguments")) {
                                                String argDelta = fn.optString("arguments", "");
                                                if (!argDelta.isEmpty()) {
                                                    tcArgs.get(idx).append(argDelta);
                                                    sendSseEvent(clientOut, "response.function_call_arguments.delta", new JSONObject()
                                                            .put("type", "response.function_call_arguments.delta")
                                                            .put("item_id", tcItemIds.get(idx))
                                                            .put("output_index", tcOutIdx.get(idx))
                                                            .put("delta", argDelta));
                                                }
                                            }
                                        }
                                    }
                                } catch (Exception ignored) {}
                            }
                            br.close();

                            JSONArray finalOutput = new JSONArray();
                            if (textStarted) {
                                String ft = fullText.toString();
                                sendSseEvent(clientOut, "response.output_text.done", new JSONObject()
                                        .put("type", "response.output_text.done")
                                        .put("item_id", msgId).put("output_index", textOutputIndex)
                                        .put("content_index", 0).put("text", ft));
                                JSONObject donePart = new JSONObject()
                                        .put("type", "output_text").put("text", ft).put("annotations", new JSONArray());
                                sendSseEvent(clientOut, "response.content_part.done", new JSONObject()
                                        .put("type", "response.content_part.done")
                                        .put("item_id", msgId).put("output_index", textOutputIndex)
                                        .put("content_index", 0).put("part", donePart));
                                JSONObject doneMsg = new JSONObject()
                                        .put("id", msgId).put("type", "message")
                                        .put("status", "completed").put("role", "assistant")
                                        .put("content", new JSONArray().put(donePart));
                                sendSseEvent(clientOut, "response.output_item.done", new JSONObject()
                                        .put("type", "response.output_item.done")
                                        .put("output_index", textOutputIndex).put("item", doneMsg));
                                finalOutput.put(doneMsg);
                            }

                            for (Integer idx : tcItemIds.keySet()) {
                                String itemId = tcItemIds.get(idx);
                                int outIdx = tcOutIdx.get(idx);
                                String argsStr = tcArgs.get(idx).toString();
                                sendSseEvent(clientOut, "response.function_call_arguments.done", new JSONObject()
                                        .put("type", "response.function_call_arguments.done")
                                        .put("item_id", itemId).put("output_index", outIdx)
                                        .put("arguments", argsStr));
                                JSONObject doneFc = new JSONObject()
                                        .put("id", itemId).put("type", "function_call")
                                        .put("status", "completed").put("call_id", tcCallIds.get(idx))
                                        .put("name", tcNames.get(idx)).put("arguments", argsStr);
                                sendSseEvent(clientOut, "response.output_item.done", new JSONObject()
                                        .put("type", "response.output_item.done")
                                        .put("output_index", outIdx).put("item", doneFc));
                                finalOutput.put(doneFc);
                            }

                            JSONObject completedResp = new JSONObject();
                            completedResp.put("id", respId);
                            completedResp.put("object", "response");
                            completedResp.put("created_at", nowSec);
                            completedResp.put("status", "completed");
                            completedResp.put("error", JSONObject.NULL);
                            completedResp.put("model", modelName);
                            completedResp.put("output", finalOutput);
                            completedResp.put("output_text", fullText.toString());
                            completedResp.put("usage", new JSONObject().put("input_tokens", 0).put("output_tokens", 0).put("total_tokens", 0));

                            sendSseEvent(clientOut, "response.completed", new JSONObject()
                                    .put("type", "response.completed").put("response", completedResp));

                            long dt = System.currentTimeMillis() - t0;
                            store.recordKeySuccess(c.provider.id, apiKey);
                            store.recordSuccess(c.model.fullId(), dt);
                            store.addLog("/v1/responses", reqModel, c.model.fullId(), 200, dt, "");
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
                if (!failedProviders.contains(c.provider.id) && (lastCode == 429 || lastCode == 401 || lastCode == 403)) {
                    store.recordFailure(c.model.fullId(), lastCode, "HTTP " + lastCode);
                    failedProviders.add(c.provider.id);
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static void sendSseEvent(OutputStream os, String event, JSONObject data) throws Exception {
        String msg = "event: " + event + "\ndata: " + data.toString() + "\n\n";
        os.write(msg.getBytes(StandardCharsets.UTF_8));
        os.flush();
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
