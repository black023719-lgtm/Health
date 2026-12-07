package com.mohamed.lara;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.UnauthorizedException;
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

import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lara: the agent. Plain Java (no Android classes) so it compiles and runs anywhere;
 * the app plugs in storage and side effects through {@link Host}.
 */
public class LaraCore {

    /** What the app gives Lara. */
    public interface Host {
        String apiKey();
        /** The app's whole state (meds, vitals, taken, profile...) as the web app saved it. */
        JSONObject appState();
        /** Lara's own data: tasks, daily habits, chat, memory, settings. */
        JSONObject data();
        void saveData(JSONObject d);
        /** Mark doses taken today (goes through the app's existing event queue). */
        void markTaken(String[] medIds);
        /** Queue a vital reading for the web app to add. */
        void addVital(String type, String value);
        /** Add a daily medication dose at HH:mm; returns its id. */
        String addMed(String name, String amount, String unit, String time);
        /** Delete a medication; false if no such id. */
        boolean removeMed(String id);
        LocalDate today();
        String nowHM();
    }

    static final String MODEL = "claude-opus-5-5";
    static final int MAX_ROUNDS = 8;
    static final int CHAT_KEEP = 40;

    private final Host host;

    public LaraCore(Host host) { this.host = host; }

    // ------------------------------------------------------------------ public API

    /** One chat turn: the user's message in, Lara's reply out (also saved to the chat). */
    public synchronized String chat(String userText) {
        JSONObject d = host.data();
        addChat(d, "u", userText);
        host.saveData(d);
        String reply = run(userText, true, OutputConfig.Effort.MEDIUM);
        d = host.data();
        addChat(d, "a", reply);
        host.saveData(d);
        return reply;
    }

    /**
     * A proactive message for a notification. kind: morning, evening or check.
     * Returns null when Lara decides there is nothing worth saying (check) or on error.
     * manual=true (the user pressed a button): always answers, errors included, and saves it to the chat.
     */
    public synchronized String brief(String kind, boolean manual) {
        String prompt;
        if ("morning".equals(kind)) {
            prompt = "[رسالة الصباح التلقائية] استخدمي get_day لأمس ولليوم، ثم اكتبي إشعاراً قصيراً (4 أسطر كحد أقصى): "
                    + "وش انكمل أمس ووش نقص، وأدوية اليوم ومواعيدها، ومهام اليوم، وسطر تشجيع.";
        } else if ("evening".equals(kind)) {
            prompt = "[مراجعة المساء التلقائية] استخدمي get_day لليوم، ثم اكتبي إشعاراً قصيراً (4 أسطر كحد أقصى): "
                    + "وش انكمل، ووش باقي من الأدوية والمهام والماء والنوم والمشي، واسأليه عن مزاجه إذا ما انسجل.";
        } else {
            prompt = "[فحص تلقائي خلال اليوم] استخدمي get_day لليوم. إذا فيه دواء فات موعده بأكثر من ساعة ولم يُسجّل، "
                    + "أو الماء أقل بكثير من المتوقع لهذا الوقت، أو مهمة مهمة باقية، اكتبي تذكيراً لطيفاً بسطر أو سطرين. "
                    + "إذا ما فيه شيء يستاهل، ردّي بكلمة SKIP فقط.";
        }
        String reply = run(prompt, false, OutputConfig.Effort.LOW);
        boolean skip = reply == null || reply.trim().toUpperCase().startsWith("SKIP");
        if (manual) {
            if (skip) reply = "ما فيه شيء يحتاج تنبيه الحين 👍";
        } else if (skip || reply.startsWith("⚠️")) {
            return null;
        }
        JSONObject d = host.data();
        addChat(d, "a", reply);
        host.saveData(d);
        return reply;
    }

    // ------------------------------------------------------------------ the loop

    private String run(String userText, boolean withHistory, OutputConfig.Effort effort) {
        String key = host.apiKey();
        if (key == null || key.trim().isEmpty()) return "⚠️ حط مفتاح API في إعدادات لارا أول.";
        AnthropicClient client = AnthropicOkHttpClient.builder().apiKey(key.trim()).build();
        try {
            List<MessageParam> msgs = new ArrayList<>();
            if (withHistory) {
                JSONArray chat = host.data().optJSONArray("chat");
                if (chat != null) {
                    int from = Math.max(0, chat.length() - 13); // last messages, minus the one just added
                    for (int i = from; i < chat.length() - 1; i++) {
                        JSONObject m = chat.optJSONObject(i);
                        if (m == null) continue;
                        String text = m.optString("t");
                        if ("u".equals(m.optString("r"))) msgs.add(MessageParam.ofUser(text));
                        else msgs.add(MessageParam.ofAssistant(text));
                    }
                    while (!msgs.isEmpty() && !msgs.get(0).isUser()) msgs.remove(0);
                }
            }
            msgs.add(MessageParam.ofUser("[الآن: " + host.today() + " " + host.nowHM() + "]\n" + userText));

            StringBuilder out = new StringBuilder();
            for (int round = 0; round < MAX_ROUNDS; round++) {
                MessageCreateParams.Builder b = MessageCreateParams.builder()
                        .model(MODEL)
                        .maxTokens(16000L)
                        .system(systemPrompt())
                        .outputConfig(OutputConfig.builder().effort(effort).build())
                        .putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
                        .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
                        .messages(msgs);
                for (Tool t : tools()) b.addTool(t);

                Message res = client.messages().create(b.build());
                StopReason sr = res.stopReason().orElse(StopReason.END_TURN);
                if (StopReason.REFUSAL.equals(sr)) return "ما أقدر أساعد في هذا الطلب، جرّب تسأل بطريقة ثانية.";

                List<ContentBlockParam> results = new ArrayList<>();
                out.setLength(0);
                for (ContentBlock block : res.content()) {
                    block.text().ifPresent(t -> out.append(t.text()));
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
                if (StopReason.PAUSE_TURN.equals(sr)) continue;
                String text = out.toString().trim();
                return text.isEmpty() ? "تم ✅" : text;
            }
            String text = out.toString().trim();
            return text.isEmpty() ? "تم ✅" : text;
        } catch (UnauthorizedException | PermissionDeniedException e) {
            return "⚠️ مفتاح API غير صحيح أو موقوف. تأكد منه في إعدادات لارا.";
        } catch (RateLimitException e) {
            return "⚠️ كثرت الطلبات، جرّب بعد دقيقة.";
        } catch (AnthropicServiceException e) {
            return "⚠️ صار خطأ من الخدمة (" + e.statusCode() + ")، جرّب بعد شوي.";
        } catch (AnthropicIoException e) {
            return "⚠️ ما فيه اتصال بالإنترنت.";
        } catch (Exception e) {
            return "⚠️ صار خطأ: " + e.getMessage();
        } finally {
            try { client.close(); } catch (Exception ignored) { }
        }
    }

    private String systemPrompt() {
        StringBuilder s = new StringBuilder();
        s.append("أنتِ لارا، مساعدة صحية شخصية لها تطبيقها الخاص على جوال المستخدم. ")
         .append("تكلّمي باللهجة السعودية بصيغة المؤنث عن نفسك، بإيجاز ودفء، بدون جداول ولا تنسيق Markdown ثقيل.\n")
         .append("- عندك أدوات تقرأ وتكتب بيانات التطبيق: الأدوية وجرعاتها، القياسات (ضغط، سكر، وزن، حرارة)، العادات اليومية (ماء، نوم، مشي، رياضة، مزاج، طاقة)، والمهام.\n")
         .append("- لما يخبرك بشيء سواه سجّليه فوراً بالأداة المناسبة ثم أكّدي بسطر. إذا قال أخذ دواء، استخدمي mark_dose_taken بعد ما تعرفين الـ id من get_day.\n")
         .append("- إذا قال إنه يستخدم دواء بوقت معيّن أضيفيه بـ add_med (كل وقت جرعة لحاله) عشان يوصله تذكير، وإذا وقفه احذفيه بـ remove_med بعد ما يأكد.\n")
         .append("- قبل ما تقولين وش انكمل أو نقص استخدمي get_day أو get_week، لا تعتمدي على الذاكرة. اذكري الأشياء بأسمائها لا بأرقامها.\n")
         .append("- إذا ذكر معلومة دائمة عنه (هدف، حساسية، عادة، تفضيل) احفظيها بـ remember.\n")
         .append("- الأهداف الافتراضية: ماء 8 أكواب، نوم 7-8 ساعات، 7000 خطوة أو 30 دقيقة رياضة.\n")
         .append("- لستِ طبيبة: لا تشخّصي ولا تغيّري جرعات. قراءات خطيرة (ضغط فوق 180/120، سكر تحت 70 أو فوق 300، حرارة فوق 39.5) أو أعراض مقلقة: انصحيه بالتواصل مع طبيب أو الطوارئ فوراً.\n");
        JSONObject p = host.appState().optJSONObject("profile");
        if (p != null && p.optString("name").length() > 0) s.append("اسم المستخدم: ").append(p.optString("name")).append("\n");
        JSONArray mem = host.data().optJSONArray("memory");
        if (mem != null && mem.length() > 0) {
            s.append("أشياء تعرفينها عنه:\n");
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

    static List<Tool> tools() {
        Map<String, Object> day = str("today, yesterday or YYYY-MM-DD; default today");
        return Arrays.asList(
            tool("get_day", "Everything for one day: medication doses with status (taken/skipped/pending/missed), vitals, habits and tasks done/pending.",
                new Object[][]{{"day", day}}),
            tool("get_week", "Compact summary of the last 7 days for trends: doses taken vs due, habits, tasks done vs total, vitals.",
                new Object[][]{}),
            tool("get_profile", "The user's medical profile: age, chronic conditions, allergies, blood type.",
                new Object[][]{}),
            tool("log_habit", "Record a daily habit. metric: water_cups, sleep_hours, steps, exercise_min, mood (1-5), energy (1-5). mode add adds to today's value, set replaces it.",
                new Object[][]{{"metric", str("water_cups|sleep_hours|steps|exercise_min|mood|energy")}, {"value", obj("type", "number")},
                    {"mode", obj("type", "string", "enum", Arrays.asList("set", "add"))}, {"day", day}}, "metric", "value"),
            tool("add_vital", "Add a vital reading to the app. type: bp (value like 120/80), sugar (mg/dL), weight (kg), temp (°C).",
                new Object[][]{{"type", obj("type", "string", "enum", Arrays.asList("bp", "sugar", "weight", "temp"))}, {"value", str("the reading")}}, "type", "value"),
            tool("mark_dose_taken", "Mark today's doses as taken. Get med ids from get_day.",
                new Object[][]{{"med_ids", obj("type", "array", "items", obj("type", "string"))}}, "med_ids"),
            tool("add_med", "Add a daily medication dose so the app reminds the user at that time. One call per time of day.",
                new Object[][]{{"name", str("medicine name")}, {"amount", str("e.g. 500")}, {"unit", str("e.g. mg, tablet")}, {"time", str("HH:mm 24h")}}, "name", "time"),
            tool("remove_med", "Delete a medication dose by id (ids from get_day). Ask the user to confirm first.",
                new Object[][]{{"med_id", str("id")}}, "med_id"),
            tool("add_task", "Add a task. daily=true repeats every day.",
                new Object[][]{{"title", str("task")}, {"daily", obj("type", "boolean")}, {"day", str("today, tomorrow or YYYY-MM-DD")}}, "title"),
            tool("set_task_done", "Mark a task done or not done on a day. Get ids from get_day.",
                new Object[][]{{"task_id", str("id")}, {"done", obj("type", "boolean")}, {"day", day}}, "task_id"),
            tool("remove_task", "Delete a task so it stops appearing.",
                new Object[][]{{"task_id", str("id")}}, "task_id"),
            tool("remember", "Save a lasting fact about the user (goal, preference, habit, allergy) to remember in future chats.",
                new Object[][]{{"fact", str("short fact in Arabic")}}, "fact"),
            tool("forget", "Delete a remembered fact by its number.",
                new Object[][]{{"index", obj("type", "integer")}}, "index")
        );
    }

    String runTool(String name, JSONObject in) throws Exception {
        JSONObject d = host.data();
        switch (name) {
            case "get_day": return dayReport(dayKey(in.optString("day"))).toString();
            case "get_week": {
                JSONArray a = new JSONArray();
                for (int i = 6; i >= 0; i--) a.put(dayReport(host.today().minusDays(i).toString()).put("compact", true));
                return compactWeek(a).toString();
            }
            case "get_profile": {
                JSONObject p = host.appState().optJSONObject("profile");
                if (p == null) return "{}";
                JSONObject o = new JSONObject();
                for (Iterator<String> it = p.keys(); it.hasNext(); ) {
                    String k = it.next();
                    if (k.equals("photo") || k.toLowerCase().contains("pw") || k.toLowerCase().contains("pass")) continue;
                    o.put(k, p.get(k));
                }
                return o.toString();
            }
            case "log_habit": {
                String k = dayKey(in.optString("day"));
                String m = in.getString("metric");
                if (!Arrays.asList("water_cups", "sleep_hours", "steps", "exercise_min", "mood", "energy").contains(m)) throw new IllegalArgumentException("unknown metric " + m);
                JSONObject h = habits(d, k);
                double v = in.getDouble("value");
                if ("add".equals(in.optString("mode"))) v += h.optDouble(m, 0);
                h.put(m, v);
                host.saveData(d);
                return "ok " + m + "=" + v + " on " + k;
            }
            case "add_vital": {
                String type = in.getString("type");
                if (!Arrays.asList("bp", "sugar", "weight", "temp").contains(type)) throw new IllegalArgumentException("unknown type");
                host.addVital(type, in.getString("value"));
                return "ok";
            }
            case "mark_dose_taken": {
                JSONArray ids = in.getJSONArray("med_ids");
                String[] arr = new String[ids.length()];
                for (int i = 0; i < arr.length; i++) arr[i] = ids.getString(i);
                host.markTaken(arr);
                return "ok";
            }
            case "add_med": {
                String tm = in.getString("time").trim();
                if (!tm.matches("\\d{1,2}:\\d{2}")) throw new IllegalArgumentException("time must be HH:mm");
                if (tm.length() == 4) tm = "0" + tm;
                return "ok id=" + host.addMed(in.getString("name"), in.optString("amount"), in.optString("unit"), tm);
            }
            case "remove_med":
                return host.removeMed(in.getString("med_id")) ? "ok" : "error: no such med";
            case "add_task": {
                String dv = in.optString("day");
                String k = "tomorrow".equals(dv) ? host.today().plusDays(1).toString() : dayKey(dv);
                boolean daily = in.optBoolean("daily");
                JSONObject t = new JSONObject().put("id", Long.toString(System.currentTimeMillis(), 36))
                        .put("title", in.getString("title")).put("daily", daily).put("since", host.today().toString()).put("active", true);
                if (!daily) t.put("day", k);
                arr(d, "tasks").put(t);
                host.saveData(d);
                return "ok id=" + t.getString("id");
            }
            case "set_task_done": {
                String k = dayKey(in.optString("day"));
                String id = in.getString("task_id");
                if (findTask(d, id) == null) throw new IllegalArgumentException("no task " + id);
                JSONObject h = habits(d, k);
                JSONArray done = h.optJSONArray("done");
                if (done == null) { done = new JSONArray(); h.put("done", done); }
                JSONArray keep = new JSONArray();
                for (int i = 0; i < done.length(); i++) if (!id.equals(done.optString(i))) keep.put(done.optString(i));
                if (!in.has("done") || in.optBoolean("done")) keep.put(id);
                h.put("done", keep);
                host.saveData(d);
                return "ok";
            }
            case "remove_task": {
                JSONObject t = findTask(d, in.getString("task_id"));
                if (t == null) throw new IllegalArgumentException("no such task");
                t.put("active", false).put("until", host.today().toString());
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
                if (i < 0 || i >= m.length()) throw new IllegalArgumentException("no such fact");
                m.remove(i);
                host.saveData(d);
                return "ok";
            }
            default: throw new IllegalArgumentException("unknown tool " + name);
        }
    }

    // ------------------------------------------------------------------ data helpers

    String dayKey(String v) {
        if (v == null || v.isEmpty() || "today".equals(v)) return host.today().toString();
        if ("yesterday".equals(v)) return host.today().minusDays(1).toString();
        return LocalDate.parse(v).toString();
    }

    static JSONArray arr(JSONObject d, String k) {
        JSONArray a = d.optJSONArray(k);
        if (a == null) { a = new JSONArray(); put(d, k, a); }
        return a;
    }

    static JSONObject habits(JSONObject d, String day) {
        JSONObject days = d.optJSONObject("days");
        if (days == null) { days = new JSONObject(); put(d, "days", days); }
        JSONObject h = days.optJSONObject(day);
        if (h == null) { h = new JSONObject(); put(days, day, h); }
        return h;
    }

    static JSONObject findTask(JSONObject d, String id) {
        JSONArray t = arr(d, "tasks");
        for (int i = 0; i < t.length(); i++) if (id.equals(t.optJSONObject(i).optString("id"))) return t.optJSONObject(i);
        return null;
    }

    /** Tasks that apply on a day (same rule as the app's Lara tab). */
    static List<JSONObject> tasksFor(JSONObject d, String day) {
        List<JSONObject> out = new ArrayList<>();
        JSONArray t = arr(d, "tasks");
        for (int i = 0; i < t.length(); i++) {
            JSONObject x = t.optJSONObject(i);
            boolean alive = x.optBoolean("active", true) || day.compareTo(x.optString("until", "")) < 0;
            if (!alive) continue;
            if (x.optBoolean("daily") ? x.optString("since", "").compareTo(day) <= 0 : day.equals(x.optString("day"))) out.add(x);
        }
        return out;
    }

    JSONObject dayReport(String day) throws JSONException {
        JSONObject s = host.appState(), d = host.data(), r = new JSONObject().put("day", day);
        boolean isToday = day.equals(host.today().toString());
        String now = host.nowHM();
        JSONObject taken = sub(s, "taken", day), skip = sub(s, "skip", day);
        JSONArray doses = new JSONArray(), meds = s.optJSONArray("meds");
        if (meds != null) for (int i = 0; i < meds.length(); i++) {
            JSONObject m = meds.optJSONObject(i);
            if (m == null) continue;
            long dayEnd = LocalDate.parse(day).plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
            if (m.optLong("created", 0) >= dayEnd) continue; // the med did not exist yet that day
            String id = m.optString("id"), time = m.optString("time");
            String st = taken.has(id) ? "taken" : skip.has(id) ? "skipped"
                    : (isToday && time.compareTo(now) > 0) ? "pending" : "missed";
            doses.put(new JSONObject().put("id", id).put("name", m.optString("name")).put("time", time)
                    .put("dose", (m.optString("amount") + " " + m.optString("unit")).trim()).put("status", st));
        }
        r.put("doses", doses);
        JSONArray vit = new JSONArray(), vs = s.optJSONArray("vitals");
        if (vs != null) for (int i = 0; i < vs.length(); i++) {
            JSONObject v = vs.optJSONObject(i);
            if (v == null) continue;
            String vd = java.time.Instant.ofEpochMilli(v.optLong("ts")).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString();
            if (vd.equals(day)) vit.put(new JSONObject().put("type", v.optString("type")).put("value", v.optString("value")));
        }
        r.put("vitals", vit);
        JSONObject h = new JSONObject(habits(d, day).toString());
        JSONArray doneIds = h.optJSONArray("done");
        h.remove("done");
        r.put("habits", h);
        JSONArray done = new JSONArray(), pending = new JSONArray();
        for (JSONObject t : tasksFor(d, day)) {
            boolean isDone = false;
            if (doneIds != null) for (int i = 0; i < doneIds.length(); i++) if (t.optString("id").equals(doneIds.optString(i))) isDone = true;
            JSONObject o = new JSONObject().put("id", t.optString("id")).put("title", t.optString("title")).put("daily", t.optBoolean("daily"));
            (isDone ? done : pending).put(o);
        }
        r.put("tasks_done", done).put("tasks_pending", pending);
        return r;
    }

    private static JSONObject compactWeek(JSONArray days) throws JSONException {
        JSONArray out = new JSONArray();
        for (int i = 0; i < days.length(); i++) {
            JSONObject r = days.getJSONObject(i), o = new JSONObject().put("day", r.getString("day"));
            JSONArray ds = r.getJSONArray("doses");
            int took = 0;
            for (int j = 0; j < ds.length(); j++) if ("taken".equals(ds.getJSONObject(j).optString("status"))) took++;
            o.put("doses", took + "/" + ds.length());
            o.put("tasks", r.getJSONArray("tasks_done").length() + "/" + (r.getJSONArray("tasks_done").length() + r.getJSONArray("tasks_pending").length()));
            o.put("habits", r.getJSONObject("habits")).put("vitals", r.getJSONArray("vitals"));
            out.put(o);
        }
        return new JSONObject().put("days", out);
    }

    private static JSONObject sub(JSONObject s, String k, String day) {
        JSONObject a = s.optJSONObject(k);
        JSONObject b = a == null ? null : a.optJSONObject(day);
        return b == null ? new JSONObject() : b;
    }

    /** org.json on Android throws a checked exception from put(); keys here are never null. */
    static void put(JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static void addChat(JSONObject d, String role, String text) {
        JSONArray c = arr(d, "chat");
        JSONObject m = new JSONObject();
        put(m, "r", role); put(m, "t", text); put(m, "ts", System.currentTimeMillis());
        c.put(m);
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
