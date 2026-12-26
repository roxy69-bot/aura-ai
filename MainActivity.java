package com.aura.ai;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
private Interpreter tflite;
private TextToSpeech tts;
private volatile boolean ttsReady = false;
private SpeechService speechService;
private Model voskModel;
private String voskLang = "";
private android.content.SharedPreferences prefs;
private static final int REQ_PICK = 100;
private static final int REQ_MIC = 101;
private File modelFile;
private ServerSocket serverSocket;
private int serverPort = -1;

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
} catch (Exception e) {
prefs = null;
}

serverPort = startLocalServer();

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
ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
ws.setSupportMultipleWindows(false);

web.setWebChromeClient(new WebChromeClient());
web.clearCache(true);

web.addJavascriptInterface(new Bridge(), "Aura");

web.setWebViewClient(new WebViewClient() {
@Override
public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest r) {
Uri u = r.getUrl();
if (u != null && "127.0.0.1".equals(u.getHost())) return false;
return true; // блокируем внешние ссылки
}

@Override
public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
Uri u = r.getUrl();
if (u != null && "127.0.0.1".equals(u.getHost())) return null; // локальный сервер
Map<String, String> h = new HashMap<>();
return new WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", h,
new ByteArrayInputStream(new byte[0]));
}
});

if (serverPort > 0) {
web.loadUrl("http://127.0.0.1:" + serverPort + "/index.html");
} else {
web.loadData("<h3 style='color:#fff;background:#09070F'>Ошибка локального сервера</h3>", "text/html", "utf-8");
}

loadTflite();

tts = new TextToSpeech(this, status -> {
if (status == TextToSpeech.SUCCESS) ttsReady = true;
});
}

// ---------- Локальный HTTP-сервер (127.0.0.1) ----------
private int startLocalServer() {
try {
serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
int port = serverSocket.getLocalPort();
Thread t = new Thread(() -> {
while (!serverSocket.isClosed()) {
try {
Socket s = serverSocket.accept();
new Thread(() -> handleClient(s)).start();
} catch (Exception e) {
break;
}
}
});
t.setDaemon(true);
t.start();
return port;
} catch (Exception e) {
return -1;
}
}

private String readLine(InputStream in) throws IOException {
ByteArrayOutputStream baos = new ByteArrayOutputStream();
int c;
while ((c = in.read()) != -1) {
if (c == '\n') break;
if (c != '\r') baos.write(c);
if (baos.size() > 8192) break;
}
if (c == -1 && baos.size() == 0) return null;
return new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
}

private void write404(OutputStream out) throws IOException {
out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
out.flush();
}

private String serverMime(String rel) {
String m = mime(rel);
if (m.startsWith("text/") || m.contains("javascript") || m.contains("json")) m += "; charset=utf-8";
return m;
}

private void handleClient(Socket sock) {
try {
sock.setSoTimeout(15000);
InputStream in = new BufferedInputStream(sock.getInputStream());
OutputStream out = new BufferedOutputStream(sock.getOutputStream());
String reqLine = readLine(in);
if (reqLine == null) { sock.close(); return; }
String[] parts = reqLine.split(" ");
String path = parts.length > 1 ? parts[1] : "/";
int qi = path.indexOf('?');
if (qi >= 0) path = path.substring(0, qi);
String range = null;
String line;
while ((line = readLine(in)) != null && !line.isEmpty()) {
int c = line.indexOf(':');
if (c > 0) {
String k = line.substring(0, c).trim().toLowerCase(Locale.ROOT);
String v = line.substring(c + 1).trim();
if (k.equals("range")) range = v;
}
}

if (path.equals("/qwen.gguf")) {
File f = modelFile;
if (f == null || !f.exists()) { write404(out); sock.close(); return; }
long len = f.length();
long start = 0, end = len - 1;
boolean partial = false;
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
StringBuilder sb = new StringBuilder();
sb.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
sb.append("Content-Type: application/octet-stream\r\n");
sb.append("Accept-Ranges: bytes\r\n");
sb.append("Content-Length: ").append(count).append("\r\n");
if (partial) sb.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(len).append("\r\n");
sb.append("Cache-Control: no-store\r\n");
sb.append("Access-Control-Allow-Origin: *\r\n");
sb.append("Connection: close\r\n\r\n");
out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
try (FileInputStream fis = new FileInputStream(f)) {
long skipped = 0;
while (skipped < start) {
long s = fis.skip(start - skipped);
if (s <= 0) break;
skipped += s;
}
byte[] buf = new byte[65536];
long left = count;
while (left > 0) {
int toRead = (int) Math.min(buf.length, left);
int n = fis.read(buf, 0, toRead);
if (n <= 0) break;
out.write(buf, 0, n);
left -= n;
}
}
out.flush();
sock.close();
return;
}

String rel;
if (path.equals("/") || path.equals("/index.html")) rel = "index.html";
else rel = path.startsWith("/") ? path.substring(1) : path;

if (!rel.equals("index.html") && !rel.startsWith("wllama/")) {
write404(out);
sock.close();
return;
}
try (InputStream ais = getAssets().open(rel)) {
ByteArrayOutputStream baos = new ByteArrayOutputStream();
byte[] buf = new byte[65536];
int n;
while ((n = ais.read(buf)) > 0) baos.write(buf, 0, n);
byte[] data = baos.toByteArray();
StringBuilder sb = new StringBuilder();
sb.append("HTTP/1.1 200 OK\r\n");
sb.append("Content-Type: ").append(serverMime(rel)).append("\r\n");
sb.append("Content-Length: ").append(data.length).append("\r\n");
sb.append("Cache-Control: no-store\r\n");
sb.append("Connection: close\r\n\r\n");
out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
out.write(data);
out.flush();
} catch (Exception e) {
write404(out);
}
sock.close();
} catch (Exception ignored) {
try { sock.close(); } catch (Exception ignored2) {}
}
}

// ---------- Общее ----------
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
buf2.put(bytes);
buf2.rewind();
tflite = new Interpreter(buf2);
} catch (Exception e) {
tflite = null;
}
}

private void pushJS(final String js) {
runOnUiThread(() -> {
if (web != null) web.evaluateJavascript(js, null);
});
}

private void pushVoiceStatus(String msg) {
pushJS("window.onVoiceStatus(" + JSONObject.quote(msg) + ")");
}

// ---------- Мост JS ----------
public class Bridge {
@JavascriptInterface public boolean modelExists() { return modelFile != null && modelFile.exists(); }
@JavascriptInterface public String baseUrl() { return "http://127.0.0.1:" + serverPort; }
@JavascriptInterface public void downloadModel() { new Thread(() -> downloadModelInternal()).start(); }
@JavascriptInterface public void deleteModel() {
if (modelFile != null && modelFile.exists()) modelFile.delete();
File part = new File(getFilesDir(), "qwen.part");
if (part.exists()) part.delete();
}
@JavascriptInterface public void onlineChat(String messagesJson) {
new Thread(() -> onlineChatInternal(messagesJson)).start();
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
@JavascriptInterface public void speak(String text) { runOnUiThread(() -> speakInternal(text)); }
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
@JavascriptInterface public String deviceInfo() { return deviceInfoInternal(); }
}

// ---------- Нативная загрузка офлайн-модели ----------
private void downloadModelInternal() {
File part = new File(getFilesDir(), "qwen.part");
try {
long free = new File(getFilesDir()).getUsableSpace();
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
long total = c.getContentLengthLong();
long loaded = 0;
long lastPush = 0;
long lastTime = 0;
try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
byte[] buf = new byte[65536];
int n;
while ((n = in.read(buf)) > 0) {
out.write(buf, 0, n);
loaded += n;
long now = System.currentTimeMillis();
if (now - lastTime > 400 || loaded - lastPush > 2000000L) {
lastTime = now;
lastPush = loaded;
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

// ---------- Онлайн без ключа (Pollinations) ----------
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
JSONObject body = new JSONObject();
body.put("model", "openai");
body.put("messages", msgs);
body.put("referrer", "aura-ai");
String resp;
try {
resp = postJson("https://text.pollinations.ai/openai?referrer=aura-ai", body.toString());
} catch (Exception postErr) {
if (hasImage) throw postErr;
String prompt = lastUserText(msgs);
if (prompt.length() > 1500) prompt = prompt.substring(0, 1500);
resp = getText("https://text.pollinations.ai/" + URLEncoder.encode(prompt, "UTF-8") + "?referrer=aura-ai");
}
String text = extractText(resp);
if (text == null || text.trim().isEmpty()) throw new IOException("Пустой ответ");
pushJS("window.onOnlineResult(" + JSONObject.quote(text) + ",true," + JSONObject.quote("") + ")");
} catch (Exception e) {
String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
pushJS("window.onOnlineResult(" + JSONObject.quote("") + ",false," + JSONObject.quote(msg) + ")");
}
}

// ---------- Фото / зрение ----------
@Override
protected void onActivityResult(int req, int res, Intent data) {
super.onActivityResult(req, res, data);
if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
try {
Bitmap bmp = MediaStore.Images.Media.getBitmap(getContentResolver(), data.getData());
sendPreview(bmp);
classify(bmp);
} catch (Exception e) {
pushJS("window.onPhotoClass('Ошибка фото',0)");
}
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
if (tflite == null) {
pushJS("window.onPhotoClass('Модель не загружена',0)");
return;
}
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
} catch (Exception e) {
pushJS("window.onPhotoClass('Ошибка распознавания',0)");
}
}

// ---------- Голос ----------
private void speakInternal(String text) {
if (tts == null || !ttsReady || text == null || text.trim().isEmpty()) return;
boolean cyr = false;
for (char ch : text.toCharArray()) {
if (ch >= 0x0400 && ch <= 0x04FF) { cyr = true; break; }
}
Locale loc = cyr ? new Locale("ru", "RU") : Locale.US;
try {
tts.setLanguage(loc);
Set<Voice> vs = tts.getVoices();
if (vs != null) {
Voice best = null;
for (Voice v : vs) {
if (v.getLocale() == null) continue;
if (!v.getLocale().getLanguage().equals(loc.getLanguage())) continue;
if (v.isNetworkConnectionRequired()) continue; // только локальный голос
String n = v.getName().toLowerCase(Locale.ROOT);
if (n.contains("female") || n.contains("ruf") || n.contains("sfl")
|| n.contains("sfg") || n.contains("amy") || n.contains("irina")
|| n.contains("milena") || n.contains("voice")) {
best = v; break;
}
}
if (best != null) tts.setVoice(best);
}
} catch (Exception ignored) {}
tts.setPitch(1.12f);
tts.setSpeechRate(0.98f);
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

// ---------- Vault ----------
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
dos.writeInt(iv.length);
dos.write(iv);
dos.write(ct);
}
return true;
} catch (Exception e) {
return false;
}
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
} catch (Exception e) {
return "";
}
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
} catch (Exception e) {
return false;
}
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
o.put("name", name);
o.put("snippet", snip);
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
try {
web.clearCache(true);
web.clearHistory();
WebStorage.getInstance().deleteAllData();
} catch (Exception ignored) {}
pushJS("if(window.onCleared)window.onCleared()");
}

private String deviceInfoInternal() {
try {
ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
int memClass = am != null ? am.getMemoryClass() : 0;
JSONObject o = new JSONObject();
o.put("model", Build.MODEL);
o.put("android", Build.VERSION.RELEASE);
o.put("ramMb", memClass);
return o.toString();
} catch (Exception e) {
return "{}";
}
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
if (serverSocket != null) { try { serverSocket.close(); } catch (Exception ignored) {} }
if (web != null) web.destroy();
super.onDestroy();
}
}
Рекомендуем приложение Gmail
Надежно, быстро и удобно
Открыть
Несортированные
(без темы)
A
Artem Ahmetov
кому: я
4 часа назадПодробнее...
package com.aura.ai;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
private Interpreter tflite;
private TextToSpeech tts;
private volatile boolean ttsReady = false;
private SpeechService speechService;
private Model voskModel;
private String voskLang = "";
private android.content.SharedPreferences prefs;
private static final int REQ_PICK = 100;
private static final int REQ_MIC = 101;
private File modelFile;
private ServerSocket serverSocket;
private int serverPort = -1;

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
} catch (Exception e) {
prefs = null;
}

serverPort = startLocalServer();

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
ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
ws.setSupportMultipleWindows(false);

web.setWebChromeClient(new WebChromeClient());
web.clearCache(true);

web.addJavascriptInterface(new Bridge(), "Aura");

web.setWebViewClient(new WebViewClient() {
@Override
public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest r) {
Uri u = r.getUrl();
if (u != null && "127.0.0.1".equals(u.getHost())) return false;
return true; // блокируем внешние ссылки
}

@Override
public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
Uri u = r.getUrl();
if (u != null && "127.0.0.1".equals(u.getHost())) return null; // локальный сервер
Map<String, String> h = new HashMap<>();
return new WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", h,
new ByteArrayInputStream(new byte[0]));
}
});

if (serverPort > 0) {
web.loadUrl("http://127.0.0.1:" + serverPort + "/index.html");
} else {
web.loadData("<h3 style='color:#fff;background:#09070F'>Ошибка локального сервера</h3>", "text/html", "utf-8");
}

loadTflite();

tts = new TextToSpeech(this, status -> {
if (status == TextToSpeech.SUCCESS) ttsReady = true;
});
}

// ---------- Локальный HTTP-сервер (127.0.0.1) ----------
private int startLocalServer() {
try {
serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
int port = serverSocket.getLocalPort();
Thread t = new Thread(() -> {
while (!serverSocket.isClosed()) {
try {
Socket s = serverSocket.accept();
new Thread(() -> handleClient(s)).start();
} catch (Exception e) {
break;
}
}
});
t.setDaemon(true);
t.start();
return port;
} catch (Exception e) {
return -1;
}
}

private String readLine(InputStream in) throws IOException {
ByteArrayOutputStream baos = new ByteArrayOutputStream();
int c;
while ((c = in.read()) != -1) {
if (c == '\n') break;
if (c != '\r') baos.write(c);
if (baos.size() > 8192) break;
}
if (c == -1 && baos.size() == 0) return null;
return new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
}

private void write404(OutputStream out) throws IOException {
out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
out.flush();
}

private String serverMime(String rel) {
String m = mime(rel);
if (m.startsWith("text/") || m.contains("javascript") || m.contains("json")) m += "; charset=utf-8";
return m;
}

private void handleClient(Socket sock) {
try {
sock.setSoTimeout(15000);
InputStream in = new BufferedInputStream(sock.getInputStream());
OutputStream out = new BufferedOutputStream(sock.getOutputStream());
String reqLine = readLine(in);
if (reqLine == null) { sock.close(); return; }
String[] parts = reqLine.split(" ");
String path = parts.length > 1 ? parts[1] : "/";
int qi = path.indexOf('?');
if (qi >= 0) path = path.substring(0, qi);
String range = null;
String line;
while ((line = readLine(in)) != null && !line.isEmpty()) {
int c = line.indexOf(':');
if (c > 0) {
String k = line.substring(0, c).trim().toLowerCase(Locale.ROOT);
String v = line.substring(c + 1).trim();
if (k.equals("range")) range = v;
}
}

if (path.equals("/qwen.gguf")) {
File f = modelFile;
if (f == null || !f.exists()) { write404(out); sock.close(); return; }
long len = f.length();
long start = 0, end = len - 1;
boolean partial = false;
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
StringBuilder sb = new StringBuilder();
sb.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
sb.append("Content-Type: application/octet-stream\r\n");
sb.append("Accept-Ranges: bytes\r\n");
sb.append("Content-Length: ").append(count).append("\r\n");
if (partial) sb.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(len).append("\r\n");
sb.append("Cache-Control: no-store\r\n");
sb.append("Access-Control-Allow-Origin: *\r\n");
sb.append("Connection: close\r\n\r\n");
out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
try (FileInputStream fis = new FileInputStream(f)) {
long skipped = 0;
while (skipped < start) {
long s = fis.skip(start - skipped);
if (s <= 0) break;
skipped += s;
}
byte[] buf = new byte[65536];
long left = count;
while (left > 0) {
int toRead = (int) Math.min(buf.length, left);
int n = fis.read(buf, 0, toRead);
if (n <= 0) break;
out.write(buf, 0, n);
left -= n;
}
}
out.flush();
sock.close();
return;
}

String rel;
if (path.equals("/") || path.equals("/index.html")) rel = "index.html";
else rel = path.startsWith("/") ? path.substring(1) : path;

if (!rel.equals("index.html") && !rel.startsWith("wllama/")) {
write404(out);
sock.close();
return;
}
try (InputStream ais = getAssets().open(rel)) {
ByteArrayOutputStream baos = new ByteArrayOutputStream();
byte[] buf = new byte[65536];
int n;
while ((n = ais.read(buf)) > 0) baos.write(buf, 0, n);
byte[] data = baos.toByteArray();
StringBuilder sb = new StringBuilder();
sb.append("HTTP/1.1 200 OK\r\n");
sb.append("Content-Type: ").append(serverMime(rel)).append("\r\n");
sb.append("Content-Length: ").append(data.length).append("\r\n");
sb.append("Cache-Control: no-store\r\n");
sb.append("Connection: close\r\n\r\n");
out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
out.write(data);
out.flush();
} catch (Exception e) {
write404(out);
}
sock.close();
} catch (Exception ignored) {
try { sock.close(); } catch (Exception ignored2) {}
}
}

// ---------- Общее ----------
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
buf2.put(bytes);
buf2.rewind();
tflite = new Interpreter(buf2);
} catch (Exception e) {
tflite = null;
}
}

private void pushJS(final String js) {
runOnUiThread(() -> {
if (web != null) web.evaluateJavascript(js, null);
});
}

private void pushVoiceStatus(String msg) {
pushJS("window.onVoiceStatus(" + JSONObject.quote(msg) + ")");
}

// ---------- Мост JS ----------
public class Bridge {
@JavascriptInterface public boolean modelExists() { return modelFile != null && modelFile.exists(); }
@JavascriptInterface public String baseUrl() { return "http://127.0.0.1:" + serverPort; }
@JavascriptInterface public void downloadModel() { new Thread(() -> downloadModelInternal()).start(); }
@JavascriptInterface public void deleteModel() {
if (modelFile != null && modelFile.exists()) modelFile.delete();
File part = new File(getFilesDir(), "qwen.part");
if (part.exists()) part.delete();
}
@JavascriptInterface public void onlineChat(String messagesJson) {
new Thread(() -> onlineChatInternal(messagesJson)).start();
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
@JavascriptInterface public void speak(String text) { runOnUiThread(() -> speakInternal(text)); }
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
@JavascriptInterface public String deviceInfo() { return deviceInfoInternal(); }
}

// ---------- Нативная загрузка офлайн-модели ----------
private void downloadModelInternal() {
File part = new File(getFilesDir(), "qwen.part");
try {
long free = new File(getFilesDir()).getUsableSpace();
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
long total = c.getContentLengthLong();
long loaded = 0;
long lastPush = 0;
long lastTime = 0;
try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
byte[] buf = new byte[65536];
int n;
while ((n = in.read(buf)) > 0) {
out.write(buf, 0, n);
loaded += n;
long now = System.currentTimeMillis();
if (now - lastTime > 400 || loaded - lastPush > 2000000L) {
lastTime = now;
lastPush = loaded;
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

// ---------- Онлайн без ключа (Pollinations) ----------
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
JSONObject body = new JSONObject();
body.put("model", "openai");
body.put("messages", msgs);
body.put("referrer", "aura-ai");
String resp;
try {
resp = postJson("https://text.pollinations.ai/openai?referrer=aura-ai", body.toString());
} catch (Exception postErr) {
if (hasImage) throw postErr;
String prompt = lastUserText(msgs);
if (prompt.length() > 1500) prompt = prompt.substring(0, 1500);
resp = getText("https://text.pollinations.ai/" + URLEncoder.encode(prompt, "UTF-8") + "?referrer=aura-ai");
}
String text = extractText(resp);
if (text == null || text.trim().isEmpty()) throw new IOException("Пустой ответ");
pushJS("window.onOnlineResult(" + JSONObject.quote(text) + ",true," + JSONObject.quote("") + ")");
} catch (Exception e) {
String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
pushJS("window.onOnlineResult(" + JSONObject.quote("") + ",false," + JSONObject.quote(msg) + ")");
}
}

// ---------- Фото / зрение ----------
@Override
protected void onActivityResult(int req, int res, Intent data) {
super.onActivityResult(req, res, data);
if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
try {
Bitmap bmp = MediaStore.Images.Media.getBitmap(getContentResolver(), data.getData());
sendPreview(bmp);
classify(bmp);
} catch (Exception e) {
pushJS("window.onPhotoClass('Ошибка фото',0)");
}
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
if (tflite == null) {
pushJS("window.onPhotoClass('Модель не загружена',0)");
return;
}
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
} catch (Exception e) {
pushJS("window.onPhotoClass('Ошибка распознавания',0)");
}
}

// ---------- Голос ----------
private void speakInternal(String text) {
if (tts == null || !ttsReady || text == null || text.trim().isEmpty()) return;
boolean cyr = false;
for (char ch : text.toCharArray()) {
if (ch >= 0x0400 && ch <= 0x04FF) { cyr = true; break; }
}
Locale loc = cyr ? new Locale("ru", "RU") : Locale.US;
try {
tts.setLanguage(loc);
Set<Voice> vs = tts.getVoices();
if (vs != null) {
Voice best = null;
for (Voice v : vs) {
if (v.getLocale() == null) continue;
if (!v.getLocale().getLanguage().equals(loc.getLanguage())) continue;
if (v.isNetworkConnectionRequired()) continue; // только локальный голос
String n = v.getName().toLowerCase(Locale.ROOT);
if (n.contains("female") || n.contains("ruf") || n.contains("sfl")
|| n.contains("sfg") || n.contains("amy") || n.contains("irina")
|| n.contains("milena") || n.contains("voice")) {
best = v; break;
}
}
if (best != null) tts.setVoice(best);
}
} catch (Exception ignored) {}
tts.setPitch(1.12f);
tts.setSpeechRate(0.98f);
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

// ---------- Vault ----------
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
dos.writeInt(iv.length);
dos.write(iv);
dos.write(ct);
}
return true;
} catch (Exception e) {
return false;
}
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
} catch (Exception e) {
return "";
}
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
} catch (Exception e) {
return false;
}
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
o.put("name", name);
o.put("snippet", snip);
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
try {
web.clearCache(true);
web.clearHistory();
WebStorage.getInstance().deleteAllData();
} catch (Exception ignored) {}
pushJS("if(window.onCleared)window.onCleared()");
}

private String deviceInfoInternal() {
try {
ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
int memClass = am != null ? am.getMemoryClass() : 0;
JSONObject o = new JSONObject();
o.put("model", Build.MODEL);
o.put("android", Build.VERSION.RELEASE);
o.put("ramMb", memClass);
return o.toString();
} catch (Exception e) {
return "{}";
}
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
if (serverSocket != null) { try { serverSocket.close(); } catch (Exception ignored) {} }
if (web != null) web.destroy();
super.onDestroy();
}
}
