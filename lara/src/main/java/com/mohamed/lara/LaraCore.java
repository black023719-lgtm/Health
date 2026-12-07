package com.mohamed.lara;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.NotFoundException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.models.messages.CodeExecutionTool20260521;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlock;
import com.anthropic.models.messages.WebFetchTool20260318;
import com.anthropic.models.messages.WebSearchTool20260318;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Lara: a personal general-purpose agent. Plain Java (no Android classes) so it compiles
 * and runs anywhere; the app plugs in storage and phone actions through {@link Host}.
 *
 * Data (one JSON object, see Host.data):
 *   chats:[{id,title,ts,msgs:[{r:"u"|"a",t,ts}]}], current:id,
 *   memory:[fact], tasks:[{id,title,done,due?}], reminders:[{id,text,at,repeat}],
 *   settings:{name,persona,model,effort,web,code,morningOn,morning,eveningOn,evening,font,theme}
 */
public class LaraCore {

    public interface Host {
        String apiKey();
        JSONObject data();
        void saveData(JSONObject d);
        /** Re-arm reminder alarms after the reminders list changed. */
        void remindersChanged();
        /** Do something on the phone (open a link, dial, set an alarm...). Returns what happened. */
        String phoneAction(String action, JSONObject args);
        LocalDateTime now();
    }

    static final String DEFAULT_MODEL = "claude-opus-5-5";
    static final List<String> MODELS = Arrays.asList("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5");
    static final int MAX_ROUNDS = 12;
    static final int HISTORY = 30;
    static final int CHAT_KEEP = 200;
    static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");

    private final Host host;

    public LaraCore(Host host) { this.host = host; }

    // ------------------------------------------------------------------ public API

    /** One chat turn in the current conversation; returns Lara's reply (also saved). */
    public synchronized String chat(String userText) {
        JSONObject d = host.data();
        JSONObject c = currentChat(d);
        addMsg(c, "u", userText);
        if (c.optString("title").isEmpty()) put(c, "title", userText.length() > 40 ? userText.substring(0, 40) + "…" : userText);
        host.saveData(d);
        String reply = run(history(c), userText, effort(d));
        d = host.data();
        addMsg(currentChat(d), "a", reply);
        host.saveData(d);
        return reply;
    }

    /**
     * A message Lara starts herself. kind: morning or evening.
     * manual=true (the user asked for it): always answers and saves to the chat.
     * manual=false (from a schedule): returns null on SKIP or error, and saves to the chat otherwise.
     */
    public synchronized String brief(String kind, boolean manual) {
        String prompt = "evening".equals(kind)
                ? "[رسالة المساء التلقائية] راجعي مهامي وتذكيراتي: وش خلّصت اليوم ووش باقي، ووش عندي بكرة. "
                  + "اكتبي إشعاراً قصيراً (4 أسطر كحد أقصى). إذا ما فيه شيء يستاهل ردّي بكلمة SKIP فقط."
                : "[رسالة الصباح التلقائية] راجعي مهامي وتذكيراتي اليوم وأي شيء تعرفينه عني يفيد اليوم، "
                  + "واكتبي رسالة صباح قصيرة (4 أسطر كحد أقصى) فيها خطة اليوم وسطر تشجيع.";
        String reply = run(new ArrayList<>(), prompt, OutputConfig.Effort.LOW);
        boolean skip = reply == null || reply.trim().toUpperCase(Locale.ROOT).startsWith("SKIP");
        if (manual) {
            if (skip) reply = tr("ما عندك شيء مهم الحين 👍", "Nothing important for now 👍", "Rien d’important pour l’instant 👍");
        } else if (skip || reply.startsWith("⚠️")) {
            return null;
        }
        JSONObject d = host.data();
        addMsg(currentChat(d), "a", reply);
        host.saveData(d);
        return reply;
    }

    // ------------------------------------------------------------------ the loop

    private List<MessageParam> history(JSONObject c) {
        List<MessageParam> msgs = new ArrayList<>();
        JSONArray m = c.optJSONArray("msgs");
        if (m == null) return msgs;
        int from = Math.max(0, m.length() - 1 - HISTORY);
        for (int i = from; i < m.length() - 1; i++) { // all but the message just added
            JSONObject x = m.optJSONObject(i);
            if (x == null || x.optString("t").isEmpty()) continue;
            boolean user = "u".equals(x.optString("r"));
            // Keep roles alternating: merge consecutive same-role messages.
            if (!msgs.isEmpty() && msgs.get(msgs.size() - 1).isUser() == user) {
                MessageParam last = msgs.remove(msgs.size() - 1);
                String prev = last.content().string().orElse("");
                msgs.add(user ? MessageParam.ofUser(prev + "\n\n" + x.optString("t")) : MessageParam.ofAssistant(prev + "\n\n" + x.optString("t")));
            } else {
                msgs.add(user ? MessageParam.ofUser(x.optString("t")) : MessageParam.ofAssistant(x.optString("t")));
            }
        }
        while (!msgs.isEmpty() && !msgs.get(0).isUser()) msgs.remove(0);
        if (!msgs.isEmpty() && msgs.get(msgs.size() - 1).isUser()) msgs.remove(msgs.size() - 1);
        return msgs;
    }

    private String run(List<MessageParam> msgs, String userText, OutputConfig.Effort effort) {
        String key = host.apiKey();
        if (key == null || key.trim().isEmpty()) return tr("⚠️ حط مفتاح API في الإعدادات أول.", "⚠️ Add your API key in Settings first.", "⚠️ Ajoutez d’abord votre clé API dans les réglages.");
        JSONObject st = settings(host.data());
        String model = MODELS.contains(st.optString("model")) ? st.optString("model") : DEFAULT_MODEL;
        AnthropicClient client = AnthropicOkHttpClient.builder().apiKey(key.trim()).build();
        try {
            msgs.add(MessageParam.ofUser("[الوقت الآن: " + host.now().format(HM) + "]\n" + userText));
            StringBuilder out = new StringBuilder();
            for (int round = 0; round < MAX_ROUNDS; round++) {
                MessageCreateParams.Builder b = MessageCreateParams.builder()
                        .model(model)
                        .maxTokens(16000L)
                        .system(systemPrompt())
                        .outputConfig(OutputConfig.builder().effort(effort).build())
                        .messages(msgs);
                if (!model.startsWith("claude-haiku")) {
                    // If a safety classifier declines, retry on a fallback model instead of stopping.
                    b.putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
                     .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"));
                }
                for (Tool t : tools()) b.addTool(t);
                if (st.optBoolean("web", true)) {
                    b.addTool(WebSearchTool20260318.builder().maxUses(5L).build());
                    b.addTool(WebFetchTool20260318.builder().maxUses(5L).build());
                }
                if (st.optBoolean("code", true)) b.addTool(CodeExecutionTool20260521.builder().build());

                Message res = client.messages().create(b.build());
                StopReason sr = res.stopReason().orElse(StopReason.END_TURN);
                if (StopReason.REFUSAL.equals(sr)) return tr("ما أقدر أساعد في هذا الطلب، جرّب تطلبه بطريقة ثانية.", "I can’t help with that request. Try asking another way.", "Je ne peux pas aider avec cette demande. Essayez autrement.");

                List<ContentBlockParam> results = new ArrayList<>();
                for (ContentBlock block : res.content()) {
                    block.text().ifPresent(t -> {
                        if (out.length() > 0 && !t.text().isEmpty()) out.append("\n\n");
                        out.append(t.text());
                    });
                    if (block.toolUse().isPresent()) {
                        ToolUseBlock tu = block.toolUse().get();
                        String result;
                        boolean err = false;
                        try {
                            result = runTool(tu.name(), toJson(tu._input()));
                        } catch (Exception e) {
                            result = "error: " + e.getMessage();
                            err = true;
                        }
                        results.add(ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                                .toolUseId(tu.id()).content(result).isError(err).build()));
                    }
                }
                msgs.add(res.toParam());
                if (StopReason.TOOL_USE.equals(sr) && !results.isEmpty()) {
                    msgs.add(MessageParam.ofUserOfContentBlockParams(results));
                    continue;
                }
                if (StopReason.PAUSE_TURN.equals(sr)) continue; // a long server-tool turn: let it carry on
                break;
            }
            String text = out.toString().trim();
            return text.isEmpty() ? tr("تم ✅", "Done ✅", "C’est fait ✅") : text;
        } catch (UnauthorizedException | PermissionDeniedException e) {
            return tr("⚠️ مفتاح API غير صحيح أو موقوف. تأكد منه في الإعدادات.", "⚠️ The API key is invalid or disabled. Check it in Settings.", "⚠️ La clé API est invalide ou désactivée. Vérifiez-la dans les réglages.");
        } catch (NotFoundException e) {
            return tr("⚠️ النموذج المختار مو متاح لحسابك. غيّره من الإعدادات.", "⚠️ The chosen model isn’t available on your account. Change it in Settings.", "⚠️ Le modèle choisi n’est pas disponible pour votre compte. Changez-le dans les réglages.");
        } catch (RateLimitException e) {
            return tr("⚠️ كثرت الطلبات، جرّب بعد دقيقة.", "⚠️ Too many requests. Try again in a minute.", "⚠️ Trop de requêtes. Réessayez dans une minute.");
        } catch (AnthropicServiceException e) {
            return tr("⚠️ صار خطأ من الخدمة (", "⚠️ Service error (", "⚠️ Erreur du service (") + e.statusCode() + tr(")، جرّب بعد شوي.", "). Try again shortly.", "). Réessayez bientôt.");
        } catch (AnthropicIoException e) {
            return tr("⚠️ ما فيه اتصال بالإنترنت.", "⚠️ No internet connection.", "⚠️ Pas de connexion Internet.");
        } catch (Exception e) {
            return tr("⚠️ صار خطأ: ", "⚠️ Error: ", "⚠️ Erreur : ") + e.getMessage();
        } finally {
            try { client.close(); } catch (Exception ignored) { }
        }
    }

    String systemPrompt() {
        JSONObject d = host.data(), st = settings(d);
        StringBuilder s = new StringBuilder();
        s.append("أنتِ ميدوزا، وكيلة ذكية شخصية تعيش في جوال المستخدم (أندرويد). تنفّذين اللي يطلبه بنفسك بدل ما تشرحين له كيف يسويه.\n")
         .append("- تكلّمي باللهجة السعودية بصيغة المؤنث عن نفسك، بإيجاز ودفء. إذا كتب بلغة ثانية ردّي بلغته.\n")
         .append("- أدواتك: البحث في الإنترنت وقراءة الصفحات للمعلومات الحديثة (أخبار، أسعار، طقس، مواعيد)، ")
         .append("تشغيل كود للحسابات والتحليل، المهام، التذكيرات بوقت محدد، الذاكرة، وأوامر الجوال عبر phone_action ")
         .append("(فتح رابط أو تطبيق، اتصال، رسالة، منبه، مؤقت، خرائط، موعد في التقويم، إيميل، مشاركة نص).\n")
         .append("- إذا الطلب واضح نفّذيه على طول ثم أكّدي بسطر. اسألي فقط إذا ناقصك معلومة ضرورية.\n")
         .append("- لا تقولين إنك سويتي شيء ما سويتيه. إذا أداة فشلت قولي له بصراحة.\n")
         .append("- \"ذكّرني\" = set_reminder بالوقت الصحيح بالنسبة للوقت الآن. \"لا تنسين\" أو معلومة دائمة عنه = remember.\n")
         .append("- للمعلومات اللي تتغير مع الوقت ابحثي ولا تعتمدين على ذاكرتك، واذكري المصدر باختصار.\n")
         .append("- استخدمي Markdown خفيف (نقاط، **عريض**) لما يفيد، بدون جداول طويلة.\n");
        String lang = lang(d);
        if ("en".equals(lang)) s.append("- The user chose English for the app: reply in natural English by default (not Arabic), unless they write to you in another language.\n");
        else if ("fr".equals(lang)) s.append("- The user chose French for the app: reply in natural French by default (not Arabic), unless they write to you in another language.\n");
        String name = st.optString("name");
        if (!name.isEmpty()) s.append("اسم المستخدم: ").append(name).append("\n");
        String persona = st.optString("persona").trim();
        if (!persona.isEmpty()) s.append("\nتعليمات المستخدم لك (التزمي فيها):\n").append(persona).append("\n");
        JSONArray mem = d.optJSONArray("memory");
        if (mem != null && mem.length() > 0) {
            s.append("\nأشياء تعرفينها عنه:\n");
            for (int i = 0; i < mem.length(); i++) s.append(i).append(". ").append(mem.optString(i)).append("\n");
        }
        return s.toString();
    }

    // ------------------------------------------------------------------ tools

    private static Tool tool(String name, String desc, Object[][] props, String... required) {
        Tool.InputSchema.Properties.Builder pb = Tool.InputSchema.Properties.builder();
        for (Object[] p : props) pb.putAdditionalProperty((String) p[0], JsonValue.from(p[1]));
        Tool.InputSchema.Builder sb = Tool.InputSchema.builder().properties(pb.build());
        if (required.length > 0) sb.required(Arrays.asList(required));
        return Tool.builder().name(name).description(desc).inputSchema(sb.build()).build();
    }

    /** Small ordered map builder (Map.of needs Android 11). */
    private static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static Map<String, Object> str(String desc) { return obj("type", "string", "description", desc); }

    static final List<String> PHONE_ACTIONS = Arrays.asList(
            "open_url", "open_app", "call", "sms", "email", "alarm", "timer", "maps", "calendar", "share");

    static List<Tool> tools() {
        return Arrays.asList(
            tool("phone_action",
                "Do something on the user's Android phone. The phone opens the right app with everything filled in; the user confirms there.\n"
                + "open_url{url} · open_app{app: app name as shown on the phone} · call{number} · sms{number,text} · email{to,subject,body} · "
                + "alarm{time:HH:mm,label} · timer{seconds,label} · maps{query} · calendar{title,start:YYYY-MM-DDTHH:mm,end?,place?} · share{text}",
                new Object[][]{{"action", obj("type", "string", "enum", PHONE_ACTIONS)},
                    {"url", str("")}, {"app", str("")}, {"number", str("phone number")}, {"text", str("")},
                    {"to", str("email")}, {"subject", str("")}, {"body", str("")}, {"time", str("HH:mm")},
                    {"seconds", obj("type", "integer")}, {"label", str("")}, {"query", str("")},
                    {"title", str("")}, {"start", str("YYYY-MM-DDTHH:mm")}, {"end", str("YYYY-MM-DDTHH:mm")}, {"place", str("")}},
                "action"),
            tool("set_reminder", "Send the user a notification at a time. repeat: none, daily or weekly.",
                new Object[][]{{"text", str("what to remind, in the user's language")}, {"at", str("YYYY-MM-DDTHH:mm local time")},
                    {"repeat", obj("type", "string", "enum", Arrays.asList("none", "daily", "weekly"))}}, "text", "at"),
            tool("list_reminders", "Upcoming reminders with ids.", new Object[][]{}),
            tool("cancel_reminder", "Cancel a reminder by id.", new Object[][]{{"id", str("id")}}, "id"),
            tool("add_task", "Add a to-do item. due is optional (YYYY-MM-DD).",
                new Object[][]{{"title", str("task")}, {"due", str("YYYY-MM-DD")}}, "title"),
            tool("list_tasks", "The to-do list with ids, done state and due dates.", new Object[][]{}),
            tool("update_task", "Mark a task done/not done, or delete it.",
                new Object[][]{{"id", str("id")}, {"done", obj("type", "boolean")}, {"delete", obj("type", "boolean")}}, "id"),
            tool("remember", "Save a lasting fact about the user (preference, goal, person, detail) for future chats.",
                new Object[][]{{"fact", str("short fact")}}, "fact"),
            tool("forget", "Delete a remembered fact by its number.",
                new Object[][]{{"index", obj("type", "integer")}}, "index")
        );
    }

    String runTool(String name, JSONObject in) throws Exception {
        JSONObject d = host.data();
        switch (name) {
            case "phone_action":
                return host.phoneAction(in.getString("action"), in);
            case "set_reminder": {
                LocalDateTime at = LocalDateTime.parse(in.getString("at").trim().replace(' ', 'T').substring(0, 16));
                if (!at.isAfter(host.now()) && "none".equals(in.optString("repeat", "none"))) throw new IllegalArgumentException("time is in the past");
                String id = "r" + Long.toString(System.currentTimeMillis(), 36);
                JSONObject r = new JSONObject();
                put(r, "id", id); put(r, "text", in.getString("text")); put(r, "at", at.format(HM));
                put(r, "repeat", in.optString("repeat", "none"));
                arr(d, "reminders").put(r);
                host.saveData(d);
                host.remindersChanged();
                return "ok id=" + id + " at " + at.format(HM);
            }
            case "list_reminders":
                return arr(d, "reminders").toString();
            case "cancel_reminder": {
                boolean ok = removeById(arr(d, "reminders"), in.getString("id"));
                if (ok) { host.saveData(d); host.remindersChanged(); }
                return ok ? "ok" : "error: no such reminder";
            }
            case "add_task": {
                JSONObject t = new JSONObject();
                put(t, "id", "t" + Long.toString(System.currentTimeMillis(), 36));
                put(t, "title", in.getString("title")); put(t, "done", false);
                if (!in.optString("due").isEmpty()) put(t, "due", in.optString("due"));
                arr(d, "tasks").put(t);
                host.saveData(d);
                return "ok id=" + t.optString("id");
            }
            case "list_tasks":
                return arr(d, "tasks").toString();
            case "update_task": {
                JSONArray ts = arr(d, "tasks");
                String id = in.getString("id");
                if (in.optBoolean("delete")) {
                    if (!removeById(ts, id)) return "error: no such task";
                } else {
                    JSONObject t = findById(ts, id);
                    if (t == null) return "error: no such task";
                    put(t, "done", in.optBoolean("done", true));
                }
                host.saveData(d);
                return "ok";
            }
            case "remember": {
                arr(d, "memory").put(in.getString("fact"));
                host.saveData(d);
                return "ok";
            }
            case "forget": {
                JSONArray m = arr(d, "memory");
                int i = in.getInt("index");
                if (i < 0 || i >= m.length()) return "error: no such fact";
                m.remove(i);
                host.saveData(d);
                return "ok";
            }
            default:
                return "error: unknown tool " + name;
        }
    }

    // ------------------------------------------------------------------ data helpers

    /** The app language: ar (default), en or fr. */
    static String lang(JSONObject d) {
        String l = settings(d).optString("lang", "ar");
        return "en".equals(l) || "fr".equals(l) ? l : "ar";
    }

    /** Picks the string for the app language. */
    static String tr(JSONObject d, String ar, String en, String fr) {
        String l = lang(d);
        return "en".equals(l) ? en : "fr".equals(l) ? fr : ar;
    }

    private String tr(String ar, String en, String fr) { return tr(host.data(), ar, en, fr); }

    static JSONObject settings(JSONObject d) {
        JSONObject s = d.optJSONObject("settings");
        return s == null ? new JSONObject() : s;
    }

    private static OutputConfig.Effort effort(JSONObject d) {
        String e = settings(d).optString("effort", "medium");
        return "low".equals(e) ? OutputConfig.Effort.LOW : "high".equals(e) ? OutputConfig.Effort.HIGH : OutputConfig.Effort.MEDIUM;
    }

    static JSONArray arr(JSONObject d, String k) {
        JSONArray a = d.optJSONArray(k);
        if (a == null) { a = new JSONArray(); put(d, k, a); }
        return a;
    }

    static JSONObject findById(JSONArray a, String id) {
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            if (x != null && id.equals(x.optString("id"))) return x;
        }
        return null;
    }

    static boolean removeById(JSONArray a, String id) {
        for (int i = a.length() - 1; i >= 0; i--) {
            JSONObject x = a.optJSONObject(i);
            if (x != null && id.equals(x.optString("id"))) { a.remove(i); return true; }
        }
        return false;
    }

    /** The open conversation, created if there is none. */
    static JSONObject currentChat(JSONObject d) {
        JSONArray chats = arr(d, "chats");
        JSONObject c = findById(chats, d.optString("current"));
        if (c == null) {
            c = new JSONObject();
            put(c, "id", "c" + Long.toString(System.currentTimeMillis(), 36));
            put(c, "title", ""); put(c, "ts", System.currentTimeMillis()); put(c, "msgs", new JSONArray());
            chats.put(c);
            put(d, "current", c.optString("id"));
        }
        return c;
    }

    /** org.json on Android throws a checked exception from put(); keys here are never null. */
    static void put(JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static void addMsg(JSONObject chat, String role, String text) {
        JSONArray c = arr(chat, "msgs");
        JSONObject m = new JSONObject();
        put(m, "r", role); put(m, "t", text); put(m, "ts", System.currentTimeMillis());
        c.put(m);
        put(chat, "ts", System.currentTimeMillis());
        while (c.length() > CHAT_KEEP) c.remove(0);
    }

    private static JSONObject toJson(JsonValue v) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = v.convert(Map.class);
            return m == null ? new JSONObject() : new JSONObject(m);
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}
