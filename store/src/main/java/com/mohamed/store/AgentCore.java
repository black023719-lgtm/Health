package com.mohamed.store;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.NotFoundException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.models.beta.sessions.SessionCreateParams;
import com.anthropic.models.beta.sessions.events.BetaManagedAgentsUserInterruptEventParams;
import com.anthropic.models.beta.sessions.events.BetaManagedAgentsUserMessageEventParams;
import com.anthropic.models.beta.sessions.events.BetaManagedAgentsUserToolConfirmationEventParams;
import com.anthropic.models.beta.sessions.events.EventSendParams;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A chat client for the "مدير المتجر الإلكتروني" Claude Managed Agent. The agent, its
 * Shopify and Gmail tools and its environment live on the Claude Platform; this class
 * keeps one session per conversation, sends the user's messages, relays what the agent
 * says and does, and asks the user before a tool call the server paused for approval.
 */
public class AgentCore {

    public interface Host {
        String apiKey();
        String agentId();
        String environmentId();
        String sessionId();
        void saveSessionId(String id);
        /** The agent said something (one finished message). */
        void agentText(String text);
        /** A short progress line: a tool in use, an error, a status. */
        void note(String text);
        /** The agent wants to run a tool the server paused for approval; blocks until answered. */
        boolean approve(String summary, String details);
        /** The turn ended (idle, error or stopped). */
        void done();
    }

    static final String DEFAULT_AGENT = "agent_01U4EGEnrNZWPJ2W6mnBjwBz";
    static final String DEFAULT_ENV = "env_01M2GiwqVP1DocFW1P5DehtR";

    private final Host host;
    private volatile String running = null;   // session id while a turn streams

    public AgentCore(Host host) { this.host = host; }

    private AnthropicClient client() {
        return AnthropicOkHttpClient.builder().apiKey(host.apiKey().trim()).build();
    }

    // ---------- conversation ----------

    /** Sends a user message and streams the agent's answer until it goes idle. */
    public void send(String text) {
        if (host.apiKey().trim().isEmpty()) { host.note("⚠️ أدخل مفتاح Claude API من الإعدادات أولاً."); host.done(); return; }
        AnthropicClient c = client();
        try {
            String sid = ensureSession(c);
            List<Object> out = new ArrayList<>();
            // A call still waiting for an answer blocks new messages: settle it first.
            out.addAll(pendingConfirmations(c, sid));
            out.add(BetaManagedAgentsUserMessageEventParams.builder().addTextContent(text).build());
            stream(c, sid, out);
        } catch (Exception e) {
            host.note(errorText(e));
        } finally {
            close(c);
            host.done();
        }
    }

    /** On app start: if the agent is waiting on an approval, ask it again and carry on. */
    public void resume() {
        if (host.apiKey().trim().isEmpty() || host.sessionId().isEmpty()) return;
        AnthropicClient c = client();
        try {
            List<Object> out = pendingConfirmations(c, host.sessionId());
            if (!out.isEmpty()) stream(c, host.sessionId(), out);
        } catch (Exception ignored) {
        } finally {
            close(c);
        }
    }

    public void interrupt() {
        String sid = running;
        if (sid == null || host.apiKey().trim().isEmpty()) return;
        AnthropicClient c = client();
        try {
            c.beta().sessions().events().send(sid, EventSendParams.builder()
                    .addEvent(BetaManagedAgentsUserInterruptEventParams.builder().build()).build());
        } catch (Exception ignored) {
        } finally {
            close(c);
        }
    }

    /** Starts a fresh conversation next time; the old session stays on the platform. */
    public void newConversation() { host.saveSessionId(""); }

    /** The current conversation as [{r:"u"|"a"|"t", t}] for the chat screen. */
    public String history() {
        JSONArray a = new JSONArray();
        if (host.apiKey().trim().isEmpty() || host.sessionId().isEmpty()) return a.toString();
        AnthropicClient c = client();
        try {
            for (JSONObject e : events(c, host.sessionId())) {
                String type = e.optString("type");
                if ("user.message".equals(type)) a.put(line("u", text(e)));
                else if ("agent.message".equals(type)) a.put(line("a", text(e)));
            }
        } catch (NotFoundException e) {
            host.saveSessionId("");
        } catch (Exception e) {
            a.put(line("t", "تعذّر تحميل المحادثة السابقة: " + errorText(e)));
        } finally {
            close(c);
        }
        return a.toString();
    }

    /** Vaults on the account, attached to each new session so MCP tools can sign in. */
    public String vaults() {
        JSONArray a = new JSONArray();
        if (host.apiKey().trim().isEmpty()) return a.toString();
        AnthropicClient c = client();
        try {
            for (Object v : c.beta().vaults().list().autoPager()) {
                JSONObject o = json(v);
                if (!o.isNull("archived_at") && !o.optString("archived_at").isEmpty()) continue;
                a.put(new JSONObject().put("id", o.optString("id")).put("name", o.optString("display_name")));
            }
        } catch (Exception e) {
            return new JSONArray().put(new JSONObject(Map.of("error", errorText(e)))).toString();
        } finally {
            close(c);
        }
        return a.toString();
    }

    // ---------- internals ----------

    private String ensureSession(AnthropicClient c) throws Exception {
        String sid = host.sessionId();
        if (!sid.isEmpty()) return sid;
        List<String> vaultIds = new ArrayList<>();
        JSONArray vs = new JSONArray(vaults());
        for (int i = 0; i < vs.length(); i++) if (vs.getJSONObject(i).has("id")) vaultIds.add(vs.getJSONObject(i).getString("id"));
        SessionCreateParams.Builder b = SessionCreateParams.builder()
                .agent(host.agentId())
                .environmentId(host.environmentId())
                .title("مدير المتجر — تطبيق الجوال");
        if (!vaultIds.isEmpty()) b.vaultIds(vaultIds);
        sid = c.beta().sessions().create(b.build()).id();
        host.saveSessionId(sid);
        host.note("بدأت محادثة جديدة مع الوكيل.");
        return sid;
    }

    /** Opens the stream, sends the events, then relays everything until the turn ends. */
    private void stream(AnthropicClient c, String sid, List<Object> toSend) throws Exception {
        running = sid;
        Set<String> seen = new HashSet<>();
        try (var stream = c.beta().sessions().events().streamStreaming(sid)) {
            send(c, sid, toSend);
            for (Object ev : stream) {
                JSONObject e = json(ev);
                String id = e.optString("id");
                if (!id.isEmpty() && !seen.add(id)) continue;
                String type = e.optString("type");
                switch (type) {
                    case "agent.message":
                        String t = text(e);
                        if (!t.isEmpty()) host.agentText(t);
                        break;
                    case "agent.tool_use":
                    case "agent.mcp_tool_use": {
                        host.note("🔧 " + toolLabel(e));
                        if ("ask".equals(e.optString("evaluated_permission"))) {
                            boolean ok = host.approve(toolLabel(e), e.optJSONObject("input") == null ? "" : e.optJSONObject("input").toString(1));
                            send(c, sid, List.of(confirmation(id, ok)));
                            if (!ok) host.note("رفضتَ هذا الإجراء.");
                        } else if ("deny".equals(e.optString("evaluated_permission"))) {
                            host.note("رفض النظام هذا الإجراء لأنه عالي الخطورة.");
                        }
                        break;
                    }
                    case "session.error":
                        host.note("⚠️ " + sessionError(e));
                        break;
                    case "session.status_terminated":
                        host.saveSessionId("");
                        host.note("انتهت هذه المحادثة. أرسل رسالتك من جديد لبدء محادثة جديدة.");
                        return;
                    case "session.status_idle": {
                        JSONObject sr = e.optJSONObject("stop_reason");
                        String why = sr == null ? "" : sr.optString("type");
                        if ("requires_action".equals(why)) break;   // an approval is on its way
                        if ("budget_reached".equals(why)) host.note("⚠️ وصلت المحادثة إلى حد الميزانية.");
                        if ("retries_exhausted".equals(why)) host.note("⚠️ تعذّر على الوكيل إكمال الطلب بعد عدة محاولات.");
                        if ("refusal".equals(why)) host.note("لا يستطيع الوكيل المساعدة في هذا الطلب.");
                        return;
                    }
                    default:
                        break;
                }
            }
        } finally {
            running = null;
        }
    }

    private static void send(AnthropicClient c, String sid, List<Object> events) {
        if (events.isEmpty()) return;
        EventSendParams.Builder b = EventSendParams.builder();
        for (Object ev : events) {
            if (ev instanceof BetaManagedAgentsUserMessageEventParams) b.addEvent((BetaManagedAgentsUserMessageEventParams) ev);
            else if (ev instanceof BetaManagedAgentsUserToolConfirmationEventParams) b.addEvent((BetaManagedAgentsUserToolConfirmationEventParams) ev);
        }
        c.beta().sessions().events().send(sid, b.build());
    }

    private static BetaManagedAgentsUserToolConfirmationEventParams confirmation(String toolUseId, boolean allow) {
        return BetaManagedAgentsUserToolConfirmationEventParams.builder()
                .toolUseId(toolUseId)
                .result(allow ? BetaManagedAgentsUserToolConfirmationEventParams.Result.ALLOW
                              : BetaManagedAgentsUserToolConfirmationEventParams.Result.DENY)
                .build();
    }

    /** Asks the user about every call still paused for approval in this session. */
    private List<Object> pendingConfirmations(AnthropicClient c, String sid) throws Exception {
        Map<String, JSONObject> asks = new LinkedHashMap<>();
        for (JSONObject e : events(c, sid)) {
            String type = e.optString("type");
            if (("agent.tool_use".equals(type) || "agent.mcp_tool_use".equals(type)) && "ask".equals(e.optString("evaluated_permission")))
                asks.put(e.optString("id"), e);
            else if ("user.tool_confirmation".equals(type)) asks.remove(e.optString("tool_use_id"));
        }
        List<Object> out = new ArrayList<>();
        for (Map.Entry<String, JSONObject> a : asks.entrySet()) {
            JSONObject e = a.getValue();
            boolean ok = host.approve(toolLabel(e), e.optJSONObject("input") == null ? "" : e.optJSONObject("input").toString(1));
            out.add(confirmation(a.getKey(), ok));
        }
        return out;
    }

    private static List<JSONObject> events(AnthropicClient c, String sid) {
        List<JSONObject> list = new ArrayList<>();
        for (Object ev : c.beta().sessions().events().list(sid).autoPager()) list.add(json(ev));
        return list;
    }

    private static String toolLabel(JSONObject e) {
        String name = e.optString("name");
        String server = e.optString("mcp_server_name");
        String where = server.contains("shopify") ? "Shopify" : server.contains("gmail") ? "Gmail" : server.isEmpty() ? "" : server;
        String n = name.replace('_', ' ').replace('-', ' ');
        if (name.matches("(?i).*(search|query|read|get|list|fetch|info).*")) n = "قراءة: " + n;
        else if (name.matches("(?i).*(send|draft|mutation|update|create|delete|publish|write).*")) n = "تنفيذ: " + n;
        return where.isEmpty() ? n : where + " — " + n;
    }

    private static String sessionError(JSONObject e) {
        JSONObject err = e.optJSONObject("error");
        String type = err == null ? "" : err.optString("type");
        if (type.contains("mcp_authentication")) return "تعذّر الدخول إلى Shopify أو Gmail. اربط الحسابين من platform.claude.com ← Vaults، ثم ابدأ محادثة جديدة.";
        if (type.contains("mcp_connection")) return "تعذّر الاتصال بخادم Shopify أو Gmail.";
        if (type.contains("billing")) return "رصيد حساب Claude API لا يكفي.";
        if (type.contains("rate_limited") || type.contains("overloaded")) return "الخدمة مشغولة، جرّب بعد قليل.";
        String msg = err == null ? "" : err.optString("message");
        return "خطأ من الوكيل" + (msg.isEmpty() ? "" : ": " + msg);
    }

    private static String text(JSONObject e) {
        JSONArray content = e.optJSONArray("content");
        StringBuilder s = new StringBuilder();
        if (content != null) for (int i = 0; i < content.length(); i++) {
            JSONObject b = content.optJSONObject(i);
            if (b != null && "text".equals(b.optString("type"))) {
                if (s.length() > 0) s.append("\n\n");
                s.append(b.optString("text"));
            }
        }
        return s.toString().trim();
    }

    private static JSONObject line(String r, String t) {
        JSONObject o = new JSONObject();
        try { o.put("r", r).put("t", t); } catch (Exception ignored) { }
        return o;
    }

    /** Any SDK model object as org.json, read from its raw JSON. */
    private static JSONObject json(Object model) {
        try {
            java.lang.reflect.Method m = model.getClass().getMethod("_json");
            @SuppressWarnings("unchecked")
            java.util.Optional<JsonValue> v = (java.util.Optional<JsonValue>) m.invoke(model);
            if (v.isPresent()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = v.get().convert(Map.class);
                if (map != null) return new JSONObject(map);
            }
        } catch (Exception ignored) { }
        return new JSONObject();
    }

    static String errorText(Exception e) {
        if (e instanceof UnauthorizedException || e instanceof PermissionDeniedException) return "مفتاح Claude API غير صحيح أو لا يملك صلاحية هذا الوكيل.";
        if (e instanceof NotFoundException) return "لم يُعثر على الوكيل أو البيئة. تأكد من المعرّفات في الإعدادات.";
        if (e instanceof RateLimitException) return "طلبات كثيرة، جرّب بعد دقيقة.";
        if (e instanceof AnthropicServiceException) return "خطأ من خدمة Claude (" + ((AnthropicServiceException) e).statusCode() + ").";
        if (e instanceof AnthropicIoException) return "لا يوجد اتصال بالإنترنت.";
        return e.getMessage() == null ? "خطأ غير معروف" : e.getMessage();
    }

    private static void close(AnthropicClient c) { try { c.close(); } catch (Exception ignored) { } }
}
