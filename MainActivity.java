package com.aura.ai;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebStorage;

import androidx.core.app.ActivityCompat;
import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tensorflow.lite.Interpreter;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.RecognitionListener;
import org.vosk.android.SpeechService;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

public class MainActivity extends Activity {
private WebView web;
private volatile Interpreter tflite;
private TextToSpeech tts;
private volatile boolean ttsReady = false;
private SpeechService speechService;
private Model voskModel;
private String voskLang = "";
private android.content.SharedPreferences prefs;
private static final int REQ_PICK = 100;
private static final int REQ_MIC = 101;
private static final String ORIGIN = "https://aura.local/";
private File modelFile;

static class LimitedInputStream extends FilterInputStream {
private long remaining;
LimitedInputStream(InputStream in, long limit) {
super(in);
this.remaining = limit;
}
@Override public int read() throws IOException {
if (remaining <= 0) return -1;
int b = super.read();
if (b >= 0) remaining--;
return b;
}
@Override public int read(byte[] b, int off, int len) throws IOException {
if (remaining <= 0) return -1;
int toRead = (int) Math.min(len, remaining);
int n = super.read(b, off, toRead);
if (n > 0) remaining -= n;
return n;
}
}

@Override
protected void onCreate(Bundle b) {
super.onCreate(b);
WebView.setWebContentsDebuggingEnabled(false);
getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
modelFile = new File(getFilesDir(), "qwen.gguf");

try {
MasterKey mk = new MasterKey.Builder(this)
.setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build();
prefs = EncryptedSharedPreferences.create(this, "aura_secure", mk,
EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM);
} catch (Exception e) { prefs = null; }

web = new WebView(this);
setContentView(web);
web.setFocusable(true);
web.setFocusableInTouchMode(true);
web.requestFocus();
web.setBackgroundColor(0xFF09070F);

WebSettings ws = web.getSettings();
ws.setJavaScriptEnabled(true);
ws.setDomStorageEnabled(true);
ws.setDatabaseEnabled(true);
ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
ws.setAllowFileAccess(false);
ws.setAllowContentAccess(false);
ws.setMediaPlaybackRequiresUserGesture(false);
ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
ws.setSupportMultipleWindows(false);

web.setWebChromeClient(new WebChromeClient());
web.clearCache(true);
web.addJavascriptInterface(new Bridge(), "Aura");

web.setWebViewClient(new WebViewClient() {
@Override
public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest r) {
Uri u = r.getUrl();
return !(u != null && "aura.local".equals(u.getHost()));
}

@Override
public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
Uri u = r.getUrl();
if (u == null || !"aura.local".equals(u.getHost())) {
return new WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", new HashMap<>(),
new ByteArrayInputStream(new byte[0]));
}
String path = u.getPath();
if (path == null || path.isEmpty() || path.equals("/")) path = "/index.html";

if (path.equals("/qwen.gguf")) {
try {
if (modelFile == null || !modelFile.exists()) {
return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(),
new ByteArrayInputStream("model not found".getBytes(StandardCharsets.UTF_8)));
}
long len = modelFile.length();
long start = 0, end = len - 1;
boolean partial = false;
Map<String, String> reqH = r.getRequestHeaders();
String range = null;
if (reqH != null) {
for (Map.Entry<String, String> en : reqH.entrySet()) {
if (en.getKey() != null && en.getKey().equalsIgnoreCase("range")) {
range = en.getValue();
break;
}
}
}
if (range != null && range.startsWith("bytes=")) {
String spec = range.substring(6);
int dash = spec.indexOf('-');
if (dash >= 0) {
String s1 = spec.substring(0, dash).trim();
String s2 = spec.substring(dash + 1).trim();
try {
if (!s1.isEmpty()) start = Long.parseLong(s1);
if (!s2.isEmpty()) end = Long.parseLong(s2);
} catch (Exception ignored) {}
if (start < 0) start = 0;
if (end >= len) end = len - 1;
if (end < start) end = len - 1;
partial = true;
}
}
long count = end - start + 1;
FileInputStream fis = new FileInputStream(modelFile);
long skipped = 0;
while (skipped < start) {
long s = fis.skip(start - skipped);
if (s <= 0) break;
skipped += s;
}
LimitedInputStream lis = new LimitedInputStream(fis, count);
Map<String, String> h = new HashMap<>();
h.put("Access-Control-Allow-Origin", "*");
h.put("Accept-Ranges", "bytes");
h.put("Cache-Control", "no-store");
h.put("Content-Length", String.valueOf(count));
if (partial) {
h.put("Content-Range", "bytes " + start + "-" + end + "/" + len);
return new WebResourceResponse("application/octet-stream", null, 206, "Partial Content", h, lis);
}
return new WebResourceResponse("application/octet-stream", null, 200, "OK", h, lis);
} catch (Exception e) {
return new WebResourceResponse("text/plain", "utf-8", 500, "Error", new HashMap<>(),
new ByteArrayInputStream(("model error: " + e).getBytes(StandardCharsets.UTF_8)));
}
}

String asset = path.startsWith("/") ? path.substring(1) : path;
try {
InputStream is = getAssets().open(asset);
Map<String, String> h = new HashMap<>();
h.put("Access-Control-Allow-Origin", "*");
h.put("Cache-Control", "no-store");
h.put("Cross-Origin-Opener-Policy", "same-origin");
h.put("Cross-Origin-Embedder-Policy", "require-corp");
return new WebResourceResponse(mime(asset), "utf-8", 200, "OK", h, is);
} catch (IOException e) {
return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(),
new ByteArrayInputStream("not found".getBytes(StandardCharsets.UTF_8)));
}
}

@Override
public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {
String desc = error != null ? String.valueOf(error.getDescription()) : "unknown";
String url = request != null && request.getUrl() != null ? request.getUrl().toString() : "";
String html = "<html><body style='background:#09070F;color:#F5F0FF;font-family:sans-serif;padding:20px'>"
+ "<h3>Ошибка WebView</h3><p style='color:#FF6B81'>" + desc + "</p>"
+ "<p style='color:#A69BB8;word-break:break-all'>" + url + "</p></body></html>";
view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
}
});

web.loadUrl(ORIGIN + "index.html");
new Thread(() -> loadTflite()).start();
tts = new TextToSpeech(this, status -> {
if (status == TextToSpeech.SUCCESS) {
ttsReady = true;
pushJS("if(window.onTtsReady)window.onTtsReady()");
}
});
}

private String mime(String path) {
String p = path.toLowerCase(Locale.ROOT);
if (p.endsWith(".html")) return "text/html";
if (p.endsWith(".js") || p.endsWith(".mjs")) return "application/javascript";
if (p.endsWith(".css")) return "text/css";
if (p.endsWith(".json")) return "application/json";
if (p.endsWith(".wasm")) return "application/wasm";
if (p.endsWith(".svg")) return "image/svg+xml";
if (p.endsWith(".png")) return "image/png";
if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
return "application/octet-stream";
}

private void loadTflite() {
try {
InputStream is = getAssets().open("model.tflite");
ByteArrayOutputStream baos = new ByteArrayOutputStream();
byte[] buf = new byte[65536];
int n;
while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
is.close();
byte[] bytes = baos.toByteArray();
ByteBuffer buf2 = ByteBuffer.allocateDirect(bytes.length);
buf2.put(bytes); buf2.rewind();
tflite = new Interpreter(buf2);
} catch (Exception e) { tflite = null; }
}

private void pushJS(final String js) {
runOnUiThread(() -> { if (web != null) web.evaluateJavascript(js, null); });
}

private void pushVoiceStatus(String msg) {
pushJS("window.onVoiceStatus(" + JSONObject.quote(msg) + ")");
}

public class Bridge {
@JavascriptInterface public boolean modelExists() { return modelFile != null && modelFile.exists(); }
@JavascriptInterface public String baseUrl() { return "https://aura.local"; }
@JavascriptInterface public void downloadModel() { new Thread(() -> downloadModelInternal()).start(); }
@JavascriptInterface public void deleteModel() {
if (modelFile != null && modelFile.exists()) modelFile.delete();
File part = new File(getFilesDir(), "qwen.part");
if (part.exists()) part.delete();
}
@JavascriptInterface public void onlineChat(String messagesJson) {
new Thread(() -> onlineChatInternal(messagesJson)).start();
}
@JavascriptInterface public void webSearch(String query) {
new Thread(() -> webSearchInternal(query)).start();
}
@JavascriptInterface public void pickImage() {
runOnUiThread(() -> {
Intent i = new Intent(Intent.ACTION_GET_CONTENT);
i.setType("image/*");
startActivityForResult(i, REQ_PICK);
});
}
@JavascriptInterface public void startVoice() { runOnUiThread(() -> startVoiceInternal()); }
@JavascriptInterface public void stopVoice() { runOnUiThread(() -> stopVoiceInternal()); }
@JavascriptInterface public void speak(String text) { runOnUiThread(() -> speakInternal(text, null)); }
@JavascriptInterface public void speakStop() { runOnUiThread(() -> { if (tts != null) tts.stop(); }); }
@JavascriptInterface public void setVaultLimitMb(int mb) { if (prefs != null) prefs.edit().putInt("vault_limit_mb", mb).apply(); }
@JavascriptInterface public int getVaultLimitMb() { return prefs != null ? prefs.getInt("vault_limit_mb", 2048) : 2048; }
@JavascriptInterface public String vaultList() { return vaultListInternal(); }
@JavascriptInterface public boolean vaultSave(String name, String content) { return vaultSaveInternal(name, content); }
@JavascriptInterface public String vaultRead(String name) { return vaultReadInternal(name); }
@JavascriptInterface public boolean vaultDelete(String name) { return vaultDeleteInternal(name); }
@JavascriptInterface public String vaultSearch(String q) { return vaultSearchInternal(q); }
@JavascriptInterface public void vaultClear() { vaultClearInternal(); }
@JavascriptInterface public void clearAll() { runOnUiThread(() -> clearAllInternal()); }

@JavascriptInterface
public String appVersion() {
try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
catch (Exception e) { return "1.0"; }
}

@JavascriptInterface
public String listVoices() {
if (tts == null || !ttsReady) return "[]";
JSONArray arr = new JSONArray();
try {
Set<Voice> vs = tts.getVoices();
if (vs != null) for (Voice v : vs) {
if (v.getLocale() == null) continue;
String lang = v.getLocale().getLanguage();
if (!"ru".equals(lang) && !"en".equals(lang)) continue;
JSONObject o = new JSONObject();
o.put("name", v.getName());
o.put("locale", v.getLocale().toString());
o.put("lang", lang);
o.put("network", v.isNetworkConnectionRequired());
o.put("quality", v.getQuality());
o.put("latency", v.getLatency());
arr.put(o);
}
} catch (Exception ignored) {}
return arr.toString();
}

@JavascriptInterface
public void setVoiceSlot(String slot, String name) {
if (prefs != null) prefs.edit().putString("voice_" + slot, name == null ? "" : name).apply();
}

@JavascriptInterface
public String getVoiceSlot(String slot) {
return prefs != null ? prefs.getString("voice_" + slot, "") : "";
}

@JavascriptInterface
public void testVoice(String text, String voiceName) {
runOnUiThread(() -> speakInternal(text, voiceName));
}

@JavascriptInterface
public void openTtsSettings() {
runOnUiThread(() -> {
try { startActivity(new Intent("com.android.settings.TTS_SETTINGS")); }
catch (Exception e1) {
try { startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (Exception ignored) {}
}
});
}

private void downloadModelInternal() {
File part = new File(getFilesDir(), "qwen.part");
try {
long free = getFilesDir().getUsableSpace();
if (free < 500L * 1024L * 1024L) {
pushJS("window.onModelDone(false," + JSONObject.quote("Недостаточно места (~400 МБ)") + ")");
return;
}
} catch (Exception ignored) {}

String[] urls = {
"https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf",
"https://hf-mirror.com/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf"
};
String lastErr = "неизвестно";
for (String url : urls) {
try {
HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
c.setInstanceFollowRedirects(true);
c.setConnectTimeout(30000);
c.setReadTimeout(90000);
c.setRequestProperty("User-Agent", "Mozilla/5.0");
c.connect();
int code = c.getResponseCode();
if (code >= 400) throw new IOException("HTTP " + code);
long total = c.getContentLengthLong(), loaded = 0, lastPush = 0, lastTime = 0;
try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
byte[] buf = new byte[65536];
int n;
while ((n = in.read(buf)) > 0) {
out.write(buf, 0, n);
loaded += n;
long now = System.currentTimeMillis();
if (now - lastTime > 400 || loaded - lastPush > 2000000L) {
lastTime = now; lastPush = loaded;
pushJS("window.onModelProgress(" + loaded + "," + (total > 0 ? total : loaded) + ")");
}
}
out.flush();
}
if (part.length() < 10000000L) throw new IOException("Слишком маленький файл");
if (modelFile.exists()) modelFile.delete();
if (!part.renameTo(modelFile)) {
try (InputStream in = new FileInputStream(part); OutputStream out = new FileOutputStream(modelFile)) {
byte[] buf = new byte[65536];
int n;
while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
}
part.delete();
}
pushJS("window.onModelDone(true," + JSONObject.quote("") + ")");
return;
} catch (Exception e) {
lastErr = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
}
}
pushJS("window.onModelDone(false," + JSONObject.quote(lastErr) + ")");
}

private String postJson(String urlStr, String json) throws Exception {
HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
c.setRequestMethod("POST");
c.setDoOutput(true);
c.setConnectTimeout(30000);
c.setReadTimeout(90000);
c.setRequestProperty("Content-Type", "application/json");
c.setRequestProperty("Accept", "application/json");
c.setRequestProperty("User-Agent", "Mozilla/5.0");
c.setRequestProperty("Referer", "https://aura.local");
byte[] data = json.getBytes(StandardCharsets.UTF_8);
c.setFixedLengthStreamingMode(data.length);
try (OutputStream os = c.getOutputStream()) { os.write(data); }
int code = c.getResponseCode();
InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
String body = readStream(is, 4 * 1024 * 1024);
if (code >= 400) throw new IOException("HTTP " + code + ": " + body.substring(0, Math.min(200, body.length())));
return body;
}

private String getText(String urlStr) throws Exception {
HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
c.setConnectTimeout(30000);
c.setReadTimeout(90000);
c.setRequestProperty("User-Agent", "Mozilla/5.0");
c.setRequestProperty("Referer", "https://aura.local");
int code = c.getResponseCode();
InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
String body = readStream(is, 2 * 1024 * 1024);
if (code >= 400) throw new IOException("HTTP " + code);
return body;
}

private String readStream(InputStream is, int max) throws IOException {
if (is == null) return "";
ByteArrayOutputStream b = new ByteArrayOutputStream();
byte[] buf = new byte[8192];
int n;
while ((n = is.read(buf)) > 0) {
b.write(buf, 0, n);
if (b.size() > max) break;
}
return new String(b.toByteArray(), StandardCharsets.UTF_8);
}

private String extractText(String body) {
try {
JSONObject o = new JSONObject(body);
JSONArray ch = o.optJSONArray("choices");
if (ch != null && ch.length() > 0) {
JSONObject m = ch.getJSONObject(0).optJSONObject("message");
if (m != null) return m.optString("content", "");
}
} catch (Exception ignored) {}
return body;
}

private String lastUserText(JSONArray msgs) {
try {
for (int i = msgs.length() - 1; i >= 0; i--) {
JSONObject m = msgs.optJSONObject(i);
if (m == null || !"user".equals(m.optString("role"))) continue;
Object c = m.opt("content");
if (c instanceof String) return (String) c;
if (c instanceof JSONArray) {
JSONArray arr = (JSONArray) c;
StringBuilder sb = new StringBuilder();
for (int j = 0; j < arr.length(); j++) {
JSONObject p = arr.optJSONObject(j);
if (p != null && "text".equals(p.optString("type"))) sb.append(p.optString("text")).append(" ");
}
if (sb.length() > 0) return sb.toString();
}
}
} catch (Exception ignored) {}
return "";
}

private void onlineChatInternal(String messagesJson) {
try {
JSONArray msgs = new JSONArray(messagesJson);
boolean hasImage = messagesJson.contains("image_url");
String lastErr = "";
String resp = null;

JSONObject pBody = new JSONObject();
pBody.put("model", "openai");
pBody.put("messages", msgs);
pBody.put("referrer", "aura-ai");

try {
resp = postJson("https://text.pollinations.ai/openai?referrer=aura-ai", pBody.toString());
} catch (Exception e1) {
lastErr = e1.getMessage() == null ? e1.toString() : e1.getMessage();
}

if (resp == null) {
try {
JSONObject hBody = new JSONObject();
hBody.put("messages", msgs);
resp = postJson("https://ai.hackclub.com/chat/completions", hBody.toString());
} catch (Exception e2) {
lastErr += "; HackClub: " + (e2.getMessage() == null ? e2.toString() : e2.getMessage());
}
}

if (resp == null) {
try {
resp = postJson("https://keylessai.thryx.workers.dev/v1/chat/completions", pBody.toString());
} catch (Exception e3) {
lastErr += "; Keyless: " + (e3.getMessage() == null ? e3.toString() : e3.getMessage());
}
}

if (resp == null && !hasImage) {
try {
String prompt = lastUserText(msgs);
if (prompt.length() > 1500) prompt = prompt.substring(0, 1500);
resp = getText("https://text.pollinations.ai/" + URLEncoder.encode(prompt, "UTF-8") + "?referrer=aura-ai");
} catch (Exception e4) {
lastErr += "; GET: " + (e4.getMessage() == null ? e4.toString() : e4.getMessage());
}
}

if (resp == null) throw new IOException(lastErr.isEmpty() ? "Нет доступных онлайн-каналов" : lastErr);
String text = extractText(resp);
if (text == null || text.trim().isEmpty()) throw new IOException("Пустой ответ");
pushJS("window.onOnlineResult(" + JSONObject.quote(text) + ",true," + JSONObject.quote("") + ")");
} catch (Exception e) {
String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
pushJS("window.onOnlineResult(" + JSONObject.quote("") + ",false," + JSONObject.quote(msg) + ")");
}
}

private String stripHtml(String s) {
if (s == null) return "";
return s.replaceAll("<[^>]+>", " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'").replaceAll("\\s+", " ").trim();
}

private void webSearchInternal(String query) {
try {
JSONArray results = new JSONArray();
String q = query == null ? "" : query.trim();
if (q.isEmpty()) {
pushJS("window.onSearchResult('[]', true)");
return;
}
boolean cyr = q.matches(".*[а-яА-ЯёЁ].*");
try {
String wiki = (cyr ? "https://ru.wikipedia.org/w/api.php?action=query&list=search&format=json&utf8=1&srlimit=3&srsearch="
: "https://en.wikipedia.org/w/api.php?action=query&list=search&format=json&utf8=1&srlimit=3&srsearch=")
+ URLEncoder.encode(q, "UTF-8");
String wBody = getText(wiki);
JSONObject wo = new JSONObject(wBody);
JSONArray sarr = wo.optJSONObject("query") != null ? wo.getJSONObject("query").optJSONArray("search") : null;
if (sarr != null) {
for (int i = 0; i < sarr.length(); i++) {
JSONObject it = sarr.getJSONObject(i);
JSONObject o = new JSONObject();
o.put("title", stripHtml(it.optString("title")));
o.put("snippet", stripHtml(it.optString("snippet")));
o.put("url", (cyr ? "https://ru.wikipedia.org/wiki/" : "https://en.wikipedia.org/wiki/")
+ URLEncoder.encode(it.optString("title").replace(' ', '_'), "UTF-8"));
results.put(o);
}
}
} catch (Exception ignored) {}

try {
String ddg = getText("https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(q, "UTF-8"));
Pattern pLink = Pattern.compile("class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", Pattern.DOTALL);
Pattern pSnip = Pattern.compile("class=\"result__snippet\"[^>]*>(.*?)</a>", Pattern.DOTALL);
Matcher mL = pLink.matcher(ddg);
Matcher mS = pSnip.matcher(ddg);
int count = 0;
while (mL.find() && count < 4) {
String url = mL.group(1);
String title = stripHtml(mL.group(2));
String snip = mS.find() ? stripHtml(mS.group(1)) : "";
if (url.startsWith("//duckduckgo.com/l/?uddg=")) {
try {
String enc = url.substring(url.indexOf("uddg=") + 5);
int amp = enc.indexOf('&');
if (amp >= 0) enc = enc.substring(0, amp);
url = URLDecoder.decode(enc, "UTF-8");
} catch (Exception ignored) {}
}
JSONObject o = new JSONObject();
o.put("title", title);
o.put("snippet", snip);
o.put("url", url);
results.put(o);
count++;
}
} catch (Exception ignored) {}

pushJS("window.onSearchResult(" + JSONObject.quote(results.toString()) + ", true)");
} catch (Exception e) {
pushJS("window.onSearchResult('[]', false)");
}
}

@Override
protected void onActivityResult(int req, int res, Intent data) {
super.onActivityResult(req, res, data);
if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
try {
Bitmap bmp = MediaStore.Images.Media.getBitmap(getContentResolver(), data.getData());
sendPreview(bmp);
classify(bmp);
} catch (Exception e) { pushJS("window.onPhotoClass('Ошибка фото',0)"); }
}
}

private void sendPreview(Bitmap bmp) {
try {
Bitmap small = Bitmap.createScaledBitmap(bmp, 480, 480, true);
ByteArrayOutputStream baos = new ByteArrayOutputStream();
small.compress(Bitmap.CompressFormat.JPEG, 80, baos);
String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
pushJS("window.onPhoto('data:image/jpeg;base64," + b64 + "')");
} catch (Exception ignored) {}
}

private void classify(Bitmap bitmap) {
if (tflite == null) { pushJS("window.onPhotoClass('Модель не загружена',0)"); return; }
try {
Bitmap resized = Bitmap.createScaledBitmap(bitmap, 256, 256, true);
ByteBuffer input = ByteBuffer.allocateDirect(1 * 256 * 256 * 3 * 4);
input.order(ByteOrder.nativeOrder());
int[] pixels = new int[256 * 256];
resized.getPixels(pixels, 0, 256, 0, 0, 256, 256);
for (int pixel : pixels) {
input.putFloat((pixel >> 16) & 0xFF);
input.putFloat((pixel >> 8) & 0xFF);
input.putFloat(pixel & 0xFF);
}
input.rewind();
float[][] output = new float[1][3];
tflite.run(input, output);
String[] names = {"Птица", "Кот", "Собака"};
int best = 0;
for (int i = 1; i < 3; i++) if (output[0][i] > output[0][best]) best = i;
int conf = Math.round(output[0][best] * 100);
pushJS("window.onPhotoClass(" + JSONObject.quote(names[best]) + "," + conf + ")");
} catch (Exception e) { pushJS("window.onPhotoClass('Ошибка распознавания',0)"); }
}

private Voice findBestVoice(Set<Voice> vs, String lang, boolean femalePreferred) {
if (vs == null) return null;
Voice best = null;
int bestScore = -1;
for (Voice v : vs) {
if (v.getLocale() == null) continue;
if (!v.getLocale().getLanguage().equals(lang)) continue;
String n = v.getName().toLowerCase(Locale.ROOT);
int score = 0;
if (!v.isNetworkConnectionRequired()) score += 20;
if (n.contains("female") || n.contains("ruf") || n.contains("sfl") || n.contains("sfg")
|| n.contains("irina") || n.contains("milena") || n.contains("alena")
|| n.contains("amy") || n.contains("samantha") || n.contains("lessac")) score += 15;
if (femalePreferred && (n.contains("male") && !n.contains("female"))) score -= 10;
if (v.getQuality() >= Voice.QUALITY_HIGH) score += 10;
if (v.getQuality() >= Voice.QUALITY_VERY_HIGH) score += 10;
if (v.getLatency() <= Voice.LATENCY_LOW) score += 5;
if (score > bestScore) { bestScore = score; best = v; }
}
return best;
}

private void speakInternal(String text, String forcedVoiceName) {
if (tts == null || !ttsReady || text == null || text.trim().isEmpty()) return;
boolean cyr = false;
for (char ch : text.toCharArray()) {
if (ch >= 0x0400 && ch <= 0x04FF) { cyr = true; break; }
}
String lang = cyr ? "ru" : "en";
Locale loc = cyr ? new Locale("ru", "RU") : Locale.US;
try {
tts.setLanguage(loc);
Set<Voice> vs = tts.getVoices();
String targetName = forcedVoiceName;
if (targetName == null || targetName.isEmpty()) {
targetName = prefs != null ? prefs.getString("voice_" + lang + "1", "") : "";
}
boolean applied = false;
if (targetName != null && !targetName.isEmpty() && vs != null) {
for (Voice v : vs) {
if (v.getName().equals(targetName)) {
tts.setVoice(v);
applied = true;
break;
}
}
}
if (!applied) {
Voice best = findBestVoice(vs, lang, true);
if (best != null) tts.setVoice(best);
}
} catch (Exception ignored) {}
tts.setPitch(1.03f);
tts.setSpeechRate(0.96f);
tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "aura");
}

private void startVoiceInternal() {
if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
pushVoiceStatus("loading");
ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
return;
}
final String lang = "ru";
pushVoiceStatus("loading");
new Thread(() -> {
try {
final File dir = ensureVosk(lang);
runOnUiThread(() -> {
try {
stopVoiceInternal();
if (voskModel == null || !voskLang.equals(lang)) {
voskModel = new Model(dir.getAbsolutePath());
voskLang = lang;
}
Recognizer rec = new Recognizer(voskModel, 16000.0f);
speechService = new SpeechService(rec, 16000.0f);
speechService.startListening(new RecognitionListener() {
@Override public void onPartialResult(String h) { speech(h, false); }
@Override public void onResult(String h) { speech(h, false); }
@Override public void onFinalResult(String h) { speech(h, true); }
@Override public void onError(Exception e) { pushVoiceStatus("error: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())); }
@Override public void onTimeout() { speech("", true); }
});
pushVoiceStatus("listening");
} catch (Exception e) {
pushVoiceStatus("error: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
}
});
} catch (Exception e) {
pushVoiceStatus("error: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
}
}).start();
}

private void speech(String hypothesis, boolean fin) {
String text = "";
try {
JSONObject o = new JSONObject(hypothesis);
text = o.optString("text", o.optString("partial", ""));
} catch (Exception ignored) {}
pushJS("window.onSpeech(" + JSONObject.quote(text) + "," + fin + ")");
}

private void stopVoiceInternal() {
if (speechService != null) {
try { speechService.stop(); } catch (Exception ignored) {}
try { speechService.shutdown(); } catch (Exception ignored) {}
speechService = null;
}
}

private void copyAssetDir(String src, File dst) throws IOException {
String[] list = getAssets().list(src);
if (list != null && list.length > 0) {
dst.mkdirs();
for (String f : list) copyAssetDir(src + "/" + f, new File(dst, f));
} else {
File parent = dst.getParentFile();
if (parent != null) parent.mkdirs();
try (InputStream in = getAssets().open(src); FileOutputStream out = new FileOutputStream(dst)) {
byte[] b = new byte[65536];
int n;
while ((n = in.read(b)) > 0) out.write(b, 0, n);
}
}
}

private File ensureVosk(String lang) throws Exception {
File dir = new File(getFilesDir(), "vosk-" + lang);
if (!new File(dir, "am/final.mdl").exists()) {
try {
String[] assets = getAssets().list("vosk-" + lang);
if (assets != null && assets.length > 0) {
dir.mkdirs();
copyAssetDir("vosk-" + lang, dir);
}
} catch (Exception ignored) {}
}
if (new File(dir, "am").exists() || new File(dir, "conf").exists()) return dir;

String url = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip";
File zip = new File(getCacheDir(), "vosk-" + lang + ".zip");
HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
c.setInstanceFollowRedirects(true);
c.setConnectTimeout(30000);
c.setReadTimeout(60000);
c.setRequestProperty("User-Agent", "Mozilla/5.0");
c.connect();
if (c.getResponseCode() >= 400) throw new IOException("HTTP " + c.getResponseCode());
try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(zip)) {
byte[] b = new byte[65536];
int n;
while ((n = in.read(b)) > 0) out.write(b, 0, n);
}
dir.mkdirs();
try (ZipInputStream z = new ZipInputStream(new FileInputStream(zip))) {
ZipEntry e;
while ((e = z.getNextEntry()) != null) {
String name = e.getName();
int idx = name.indexOf('/');
if (idx >= 0) name = name.substring(idx + 1);
if (name.isEmpty()) continue;
File f = new File(dir, name);
if (e.isDirectory()) { f.mkdirs(); continue; }
File parent = f.getParentFile();
if (parent != null) parent.mkdirs();
try (FileOutputStream out = new FileOutputStream(f)) {
byte[] b = new byte[65536];
int n;
while ((n = z.read(b)) > 0) out.write(b, 0, n);
}
}
}
zip.delete();
return dir;
}

@Override
public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
super.onRequestPermissionsResult(req, perms, grants);
if (req == REQ_MIC) {
if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) startVoiceInternal();
else pushVoiceStatus("error: Нет разрешения на микрофон");
}
}

private File vaultDir() {
File d = new File(getFilesDir(), "vault");
if (!d.exists()) d.mkdirs();
return d;
}

private String sanitize(String n) {
if (n == null) n = "note";
n = n.replace("/", "_").replace("\\", "_").replace("..", "_").trim();
if (n.isEmpty()) n = "note";
return n;
}

private SecretKey vaultKey() throws Exception {
KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
ks.load(null);
if (!ks.containsAlias("aura_vault")) {
KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
kg.init(new KeyGenParameterSpec.Builder("aura_vault",
KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
.setBlockModes(KeyProperties.BLOCK_MODE_GCM)
.setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
.setKeySize(256).build());
kg.generateKey();
}
return (SecretKey) ks.getKey("aura_vault", null);
}

private long vaultTotalSize() {
long s = 0;
File[] fs = vaultDir().listFiles();
if (fs != null) for (File f : fs) s += f.length();
return s;
}

private boolean vaultSaveInternal(String name, String content) {
try {
String fn = sanitize(name);
byte[] data = content.getBytes(StandardCharsets.UTF_8);
int limit = prefs != null ? prefs.getInt("vault_limit_mb", 2048) : 2048;
long limitBytes = (long) limit * 1024L * 1024L;
File outFile = new File(vaultDir(), fn + ".enc");
long current = vaultTotalSize();
if (outFile.exists()) current -= outFile.length();
if (current + data.length + 16 > limitBytes) return false;
SecretKey key = vaultKey();
Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
c.init(Cipher.ENCRYPT_MODE, key);
byte[] iv = c.getIV();
byte[] ct = c.doFinal(data);
try (DataOutputStream dos = new DataOutputStream(new FileOutputStream(outFile))) {
dos.writeInt(iv.length); dos.write(iv); dos.write(ct);
}
return true;
} catch (Exception e) { return false; }
}

private String vaultReadInternal(String name) {
try {
String fn = sanitize(name);
File f = new File(vaultDir(), fn + ".enc");
if (!f.exists()) return "";
try (java.io.DataInputStream dis = new java.io.DataInputStream(new FileInputStream(f))) {
int ivLen = dis.readInt();
byte[] iv = new byte[ivLen];
dis.readFully(iv);
byte[] ct = new byte[(int) (f.length() - 4 - ivLen)];
dis.readFully(ct);
Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
c.init(Cipher.DECRYPT_MODE, vaultKey(), new GCMParameterSpec(128, iv));
byte[] pt = c.doFinal(ct);
return new String(pt, StandardCharsets.UTF_8);
}
} catch (Exception e) { return ""; }
}

private String vaultListInternal() {
JSONArray arr = new JSONArray();
try {
File[] fs = vaultDir().listFiles();
if (fs != null) {
for (File f : fs) {
if (!f.getName().endsWith(".enc")) continue;
JSONObject o = new JSONObject();
o.put("name", f.getName().substring(0, f.getName().length() - 4));
o.put("size", f.length());
arr.put(o);
}
}
} catch (Exception ignored) {}
return arr.toString();
}

private boolean vaultDeleteInternal(String name) {
try {
File f = new File(vaultDir(), sanitize(name) + ".enc");
return f.exists() && f.delete();
} catch (Exception e) { return false; }
}

private String vaultSearchInternal(String q) {
JSONArray arr = new JSONArray();
try {
String ql = q == null ? "" : q.toLowerCase(Locale.ROOT);
if (ql.isEmpty()) return arr.toString();
File[] fs = vaultDir().listFiles();
if (fs == null) return arr.toString();
int count = 0;
for (File f : fs) {
if (!f.getName().endsWith(".enc")) continue;
if (count++ > 200) break;
String name = f.getName().substring(0, f.getName().length() - 4);
String text = vaultReadInternal(name);
if (text.length() > 200000) text = text.substring(0, 200000);
String tl = text.toLowerCase(Locale.ROOT);
int pos = tl.indexOf(ql);
if (pos < 0) continue;
int from = Math.max(0, pos - 80);
int to = Math.min(text.length(), pos + ql.length() + 120);
String snip = text.substring(from, to).replace("\n", " ");
JSONObject o = new JSONObject();
o.put("name", name); o.put("snippet", snip);
arr.put(o);
}
} catch (Exception ignored) {}
return arr.toString();
}

private void vaultClearInternal() {
File[] fs = vaultDir().listFiles();
if (fs != null) for (File f : fs) f.delete();
}

private void clearAllInternal() {
vaultClearInternal();
if (prefs != null) prefs.edit().clear().apply();
try { web.clearCache(true); web.clearHistory(); WebStorage.getInstance().deleteAllData(); } catch (Exception ignored) {}
pushJS("if(window.onCleared)window.onCleared()");
}

@Override
public void onBackPressed() {
if (web != null && web.canGoBack()) web.goBack();
else super.onBackPressed();
}

@Override protected void onPause() { if (web != null) web.onPause(); super.onPause(); }
@Override protected void onResume() { super.onResume(); if (web != null) web.onResume(); }

@Override
protected void onDestroy() {
stopVoiceInternal();
if (tts != null) tts.shutdown();
if (tflite != null) tflite.close();
if (web != null) web.destroy();
super.onDestroy();
}
}

