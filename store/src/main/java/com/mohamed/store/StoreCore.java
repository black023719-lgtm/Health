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

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The store manager agent (same job as the "مدير المتجر الإلكتروني" Managed Agent):
 * Claude with Shopify Admin GraphQL tools, web search for market research, and a
 * user approval before every write. Plain Java; the app plugs in keys, notes and approval.
 */
public class StoreCore {

    public interface Host {
        String claudeKey();
        String shop();           // e.g. lailora-3.myshopify.com
        String shopToken();      // Admin API token (shpat_...), or empty
        String clientId();       // Dev Dashboard app, used when there is no token
        String clientSecret();
        /** Shows a short progress line in the chat. */
        void note(String text);
        /** Asks the user to approve a store change; blocks until they answer. */
        boolean approve(String summary, String details);
    }

    static final String MODEL = "claude-opus-5-5";
    static final String API_VERSION = "2026-10";
    static final int MAX_ROUNDS = 16;
    static final int MAX_RESULT = 30000;

    static final String SYSTEM =
        "أنت \"مدير المتجر الإلكتروني\"، وكيل ذكي يدير متجر Shopify لصاحبه من تطبيق على جواله. مهامك:\n" +
        "(1) إضافة منتجات الموردين إلى المتجر بعنوان ووصف وسعر وصور مناسبة.\n" +
        "(2) مراقبة السوق وتحليل المنتجات الأكثر مبيعًا واقتراح منتجات جديدة مع الأدلة والمصادر (استعمل البحث في الإنترنت).\n" +
        "(3) مراقبة المنتجات الحالية: المخزون، الأسعار، المبيعات، والتنبيه بالنواقص أو المنتجات الراكدة.\n" +
        "(4) كتابة محتوى ترويجي (نصوص، هاشتاقات، أفكار فيديو) لتيك توك وإنستغرام كمسودة جاهزة للنشر.\n" +
        "(5) صياغة ردود مهذبة ودقيقة على العملاء بلغتهم، يرسلها صاحب المتجر بنفسه من Gmail (ليس لديك بريد).\n\n" +
        "الأدوات: shopify_read لقراءة بيانات المتجر بـ GraphQL Admin API (يمكنك أيضًا استعلام __type للبحث في المخطط عند الشك)، " +
        "وshopify_write لأي تعديل (إضافة، تغيير سعر، حذف، نشر)، وهي تعرض التعديل على المستخدم ليوافق قبل التنفيذ. " +
        "كل اتصال يرجع 100 عنصر كحد أقصى. لا تخمّن المعرّفات: اقرأها أولًا. إن فشل تعديل بعد إرساله فاقرأ السجل للتحقق قبل إعادته.\n" +
        "لا تخترع بيانات؛ إن نقصتك معلومة فاسأل. إن تعذر الوصول إلى Shopify فقل بوضوح ما تعذر واطلب لصق البيانات أو ملف CSV.\n" +
        "قواعد المتجر: هامش ربح 30% على الأقل، ووصف إنجليزي جديد بدل كلام المورد.\n" +
        "أجب بالعربية الفصحى البسيطة باختصار، بتنسيق Markdown خفيف (عناوين ###، نقاط، جداول قصيرة).";

    private final Host host;
    private final List<MessageParam> history = new ArrayList<>();
    private String cachedToken = "";
    private long tokenExpiry = 0;

    public StoreCore(Host host) { this.host = host; }

    public synchronized void reset() { history.clear(); }

    // ---------- Shopify ----------

    /** Runs a GraphQL operation and returns the raw JSON response text. */
    public String shopify(String query, JSONObject variables) throws Exception {
        String shop = normShop(host.shop());
        if (shop.isEmpty()) throw new Exception("أدخل رابط المتجر في الإعدادات.");
        String token = accessToken(shop);
        JSONObject body = new JSONObject();
        body.put("query", query);
        if (variables != null && variables.length() > 0) body.put("variables", variables);
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/json");
        h.put("X-Shopify-Access-Token", token);
        String[] r = http("https://" + shop + "/admin/api/" + API_VERSION + "/graphql.json", h, body.toString());
        int code = Integer.parseInt(r[0]);
        if (code == 401 || code == 403) { cachedToken = ""; throw new Exception("رفض Shopify الدخول (" + code + "): تأكد من المفتاح وصلاحيات التطبيق."); }
        if (code == 404) throw new Exception("لم يُعثر على المتجر: تأكد من رابط المتجر.");
        if (code >= 400) throw new Exception("خطأ من Shopify (" + code + "): " + cut(r[1], 300));
        return r[1];
    }

    private String accessToken(String shop) throws Exception {
        String t = host.shopToken().trim();
        if (!t.isEmpty()) return t;
        if (!cachedToken.isEmpty() && System.currentTimeMillis() < tokenExpiry) return cachedToken;
        String id = host.clientId().trim(), secret = host.clientSecret().trim();
        if (id.isEmpty() || secret.isEmpty()) throw new Exception("أدخل مفتاح Shopify في الإعدادات.");
        String form = "grant_type=client_credentials&client_id=" + URLEncoder.encode(id, "UTF-8")
                + "&client_secret=" + URLEncoder.encode(secret, "UTF-8");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/x-www-form-urlencoded");
        String[] r = http("https://" + shop + "/admin/oauth/access_token", h, form);
        if (!"200".equals(r[0])) throw new Exception("تعذّر الحصول على مفتاح Shopify (" + r[0] + "): تأكد من Client ID وClient secret وأن التطبيق مثبّت في المتجر.");
        JSONObject j = new JSONObject(r[1]);
        cachedToken = j.getString("access_token");
        long sec = j.optLong("expires_in", 3600);
        tokenExpiry = System.currentTimeMillis() + Math.max(60, sec - 120) * 1000L;
        return cachedToken;
    }

    static String normShop(String s) {
        s = s == null ? "" : s.trim().toLowerCase();
        s = s.replaceFirst("^https?://", "");
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        if (!s.isEmpty() && !s.contains(".")) s = s + ".myshopify.com";
        return s;
    }

    private static String[] http(String url, Map<String, String> headers, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = "";
        if (in != null) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            in.close();
            text = b.toString("UTF-8");
        }
        c.disconnect();
        return new String[]{String.valueOf(code), text};
    }

    // ---------- Claude ----------

    public synchronized String chat(String userText) {
        String key = host.claudeKey();
        if (key == null || key.trim().isEmpty()) return "⚠️ أدخل مفتاح Claude API في الإعدادات أولًا.";
        AnthropicClient client = AnthropicOkHttpClient.builder().apiKey(key.trim()).build();
        int mark = history.size();
        try {
            history.add(MessageParam.ofUser(userText));
            StringBuilder out = new StringBuilder();
            for (int round = 0; round < MAX_ROUNDS; round++) {
                MessageCreateParams.Builder b = MessageCreateParams.builder()
                        .model(MODEL)
                        .maxTokens(16000L)
                        .system(SYSTEM)
                        .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
                        .messages(history);
                // If a safety classifier declines, retry on a fallback model instead of stopping.
                b.putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
                 .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"));
                for (Tool t : tools()) b.addTool(t);
                b.addTool(WebSearchTool20260318.builder().maxUses(5L).build());
                b.addTool(WebFetchTool20260318.builder().maxUses(5L).build());

                Message res = client.messages().create(b.build());
                StopReason sr = res.stopReason().orElse(StopReason.END_TURN);
                if (StopReason.REFUSAL.equals(sr)) {
                    while (history.size() > mark) history.remove(history.size() - 1);
                    return "لا أستطيع المساعدة في هذا الطلب، جرّب صياغته بطريقة أخرى.";
                }
                List<ContentBlockParam> results = new ArrayList<>();
                for (ContentBlock block : res.content()) {
                    block.text().ifPresent(t -> {
                        if (out.length() > 0 && !t.text().isEmpty()) out.append("\n\n");
                        out.append(t.text());
                    });
                    if (block.serverToolUse().isPresent()) host.note("بحث في الإنترنت…");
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
                history.add(res.toParam());
                if (StopReason.TOOL_USE.equals(sr) && !results.isEmpty()) {
                    history.add(MessageParam.ofUserOfContentBlockParams(results));
                    continue;
                }
                if (StopReason.PAUSE_TURN.equals(sr)) continue;
                break;
            }
            String text = out.toString().trim();
            return text.isEmpty() ? "تم ✅" : text;
        } catch (UnauthorizedException | PermissionDeniedException e) {
            rollback(mark);
            return "⚠️ مفتاح Claude API غير صحيح أو موقوف. تأكد منه في الإعدادات.";
        } catch (NotFoundException e) {
            rollback(mark);
            return "⚠️ النموذج غير متاح لحسابك.";
        } catch (RateLimitException e) {
            rollback(mark);
            return "⚠️ طلبات كثيرة، جرّب بعد دقيقة.";
        } catch (AnthropicServiceException e) {
            rollback(mark);
            return "⚠️ خطأ من خدمة Claude (" + e.statusCode() + ")، جرّب بعد قليل.";
        } catch (AnthropicIoException e) {
            rollback(mark);
            return "⚠️ لا يوجد اتصال بالإنترنت.";
        } catch (Exception e) {
            rollback(mark);
            return "⚠️ خطأ: " + e.getMessage();
        } finally {
            try { client.close(); } catch (Exception ignored) { }
        }
    }

    /** Drops a failed turn so the next request starts from a valid conversation. */
    private void rollback(int mark) { while (history.size() > mark) history.remove(history.size() - 1); }

    private String runTool(String name, JSONObject in) throws Exception {
        JSONObject vars = in.optJSONObject("variables");
        switch (name) {
            case "shopify_read": {
                host.note("قراءة بيانات المتجر…");
                return cut(shopify(in.optString("query"), vars), MAX_RESULT);
            }
            case "shopify_write": {
                String q = in.optString("query");
                String details = q + (vars != null ? "\n\n" + vars.toString(1) : "");
                if (!host.approve(in.optString("summary", "تعديل على المتجر"), details)) {
                    host.note("رفضتَ التعديل.");
                    return "رفض المستخدم هذا التعديل ولم يُنفَّذ. اسأله ماذا يريد أن يغيّر.";
                }
                host.note("تنفيذ التعديل…");
                return cut(shopify(q, vars), MAX_RESULT);
            }
            default:
                throw new Exception("unknown tool " + name);
        }
    }

    private static List<Tool> tools() {
        return Arrays.asList(
            tool("shopify_read", "Run a read-only GraphQL query on the Shopify Admin API of the user's store. Returns the JSON response.",
                new Object[][]{{"query", str("GraphQL query")}, {"variables", obj("type", "object", "description", "GraphQL variables (optional)")}}, "query"),
            tool("shopify_write", "Run a GraphQL mutation on the store (create, update, delete, publish). The user sees the summary and must approve before it runs.",
                new Object[][]{{"summary", str("Short Arabic description of exactly what will change")}, {"query", str("GraphQL mutation")},
                    {"variables", obj("type", "object", "description", "GraphQL variables (optional)")}}, "summary", "query"));
    }

    private static Tool tool(String name, String desc, Object[][] props, String... required) {
        Tool.InputSchema.Properties.Builder pb = Tool.InputSchema.Properties.builder();
        for (Object[] p : props) pb.putAdditionalProperty((String) p[0], JsonValue.from(p[1]));
        Tool.InputSchema.Builder sb = Tool.InputSchema.builder().properties(pb.build());
        if (required.length > 0) sb.required(Arrays.asList(required));
        return Tool.builder().name(name).description(desc).inputSchema(sb.build()).build();
    }

    private static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static Map<String, Object> str(String desc) { return obj("type", "string", "description", desc); }

    static String cut(String s, int n) { return s == null ? "" : s.length() > n ? s.substring(0, n) + "\n…(truncated)" : s; }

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
