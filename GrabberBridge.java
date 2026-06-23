package com.mavis.grabber;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Patterns;
import android.webkit.MimeTypeMap;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.getcapacitor.JSObject;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GrabberBridge - core logic for video extraction and downloading.
 *
 * Designed to be callable directly (not through Capacitor's PluginCall
 * system). Methods are dispatched from MainActivity via dispatch(),
 * which calls the appropriate method with parsed JSON args.
 *
 * Progress callbacks: emits events back to the WebView through the
 * MainActivity instance passed in each dispatch.
 */
public class GrabberBridge {

    private static final String USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    // Backend endpoint (set via setBackend / setBackendKey from JS settings)
    private String backendUrl = "";
    private String backendKey = "";

    private Activity activity;
    private String progressCallbackId;

    public void setBackend(String url) { this.backendUrl = url == null ? "" : url.trim(); }
    public void setBackendKey(String key) { this.backendKey = key == null ? "" : key.trim(); }

    public void setActivity(Activity a) { this.activity = a; }

    /** Set the callbackId that will receive progress events for the current download */
    public void setProgressCallback(String id) { this.progressCallbackId = id; }

    public void dispatch(String method, JSONObject args, String callbackId, MainActivity host) {
        try {
            switch (method) {
                case "fetch":       doFetch(args, callbackId, host); break;
                case "download":    doDownload(args, callbackId, host); break;
                case "share":       doShare(args, callbackId, host); break;
                case "shareUrl":    doShareUrl(args, callbackId, host); break;
                case "deleteFile":  doDeleteFile(args, callbackId, host); break;
                case "getClipboard":doGetClipboard(args, callbackId, host); break;
                case "setClipboard":doSetClipboard(args, callbackId, host); break;
                case "setBackend":  doSetBackend(args, callbackId, host); break;
                default: host.emitResult(callbackId, false, "Unknown method: " + method, null);
            }
        } catch (Throwable t) {
            host.emitResult(callbackId, false, t.getMessage(), null);
        }
    }

    private void doSetBackend(JSONObject args, String id, MainActivity host) {
        setBackend(args.optString("url", ""));
        setBackendKey(args.optString("key", ""));
        JSObject r = new JSObject();
        r.put("url", backendUrl);
        r.put("hasKey", !backendKey.isEmpty());
        host.emitResult(id, true, null, r);
    }

    /* ============== FETCH ============== */
    private void doFetch(JSONObject args, String id, MainActivity host) {
        String url = args.optString("url", null);
        if (url == null || url.isEmpty()) { host.emitResult(id, false, "url required", null); return; }

        // Try backend first if configured (yt-dlp gives full quality list)
        if (!backendUrl.isEmpty()) {
            try {
                String resp = httpPostJson(backendUrl + "/info", "{\"url\":\"" + jsonEscape(url) + "\"}");
                if (resp != null && resp.startsWith("{")) {
                    JSONObject j = new JSONObject(resp);
                    if (j.has("error")) {
                        host.emitResult(id, false, j.optString("error"), null);
                        return;
                    }
                    JSObject r = new JSObject();
                    r.put("platform", j.optString("platform", detectPlatform(url)));
                    r.put("platformLabel", platformLabel(r.optString("platform")));
                    r.put("title", j.optString("title", "Video"));
                    r.put("author", j.optString("author", ""));
                    r.put("description", j.optString("description", ""));
                    r.put("thumb", j.optString("thumb", ""));
                    r.put("duration", j.optInt("duration", 0));
                    r.put("url", url);
                    // Build qualities array from backend formats
                    JSONArray qs = new JSONArray();
                    JSONArray formats = j.optJSONArray("formats");
                    JSONArray direct = j.optJSONArray("direct_urls");
                    if (formats != null) {
                        for (int i = 0; i < formats.length(); i++) {
                            JSONObject f = formats.optJSONObject(i);
                            if (f == null) continue;
                            int h = f.optInt("height", 0);
                            // Skip audio-only formats for the simple picker
                            String note = f.optString("note", "");
                            if (note.toLowerCase().contains("audio only")) continue;
                            String label;
                            if (h >= 2160) label = "4K";
                            else if (h >= 1440) label = "1440p";
                            else if (h >= 1080) label = "1080p";
                            else if (h >= 720) label = "720p";
                            else if (h >= 480) label = "480p";
                            else if (h >= 360) label = "360p";
                            else if (h >= 240) label = "240p";
                            else if (h > 0) label = h + "p";
                            else label = f.optString("ext", "mp4").toUpperCase();
                            String size = f.optString("size_human", "");
                            JSONObject q = new JSONObject();
                            q.put("id", f.optString("format_id", "best"));
                            q.put("label", label);
                            q.put("size", size);
                            q.put("note", note);
                            qs.put(q);
                            if (qs.length() >= 8) break; // keep UI clean
                        }
                    }
                    if (qs.length() == 0) {
                        // No formats parsed — show generic best
                        qs.put(qOpt("En iyi", "best", ""));
                    }
                    r.put("qualities", qs);
                    // Stash direct URLs on the result for the download step
                    if (direct != null) {
                        JSONArray dArr = new JSONArray();
                        for (int i = 0; i < direct.length(); i++) dArr.put(direct.optString(i));
                        r.put("direct_urls", dArr);
                    }
                    host.emitResult(id, true, null, r);
                    return;
                }
            } catch (Throwable t) {
                log("backend fetch failed, falling back: " + t.getMessage());
            }
        }

        // Fallback: embedded scraping
        new Thread(() -> {
            try {
                String html = httpGet(url, null);
                String platform = detectPlatform(url);
                String title = matchFirst(html, "<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']");
                if (title.isEmpty()) title = matchFirst(html, "<title>([^<]+)</title>");
                String author = matchFirst(html, "<meta[^>]+property=[\"']og:site_name[\"'][^>]+content=[\"']([^\"']+)[\"']");
                String thumb = matchFirst(html, "<meta[^>]+property=[\"']og:image[\"'][^>]+content=[\"']([^\"']+)[\"']");
                String desc  = matchFirst(html, "<meta[^>]+property=[\"']og:description[\"'][^>]+content=[\"']([^\"']+)[\"']");

                JSONArray qs = new JSONArray();
                if ("yt".equals(platform)) {
                    qs.put(qOpt("MP4 · 360p", "360",  "~25 MB"));
                    qs.put(qOpt("MP4 · 720p", "720",  "~60 MB"));
                    qs.put(qOpt("MP4 · 1080p","1080", "~150 MB"));
                } else if ("tt".equals(platform)) {
                    qs.put(qOpt("Filigransız", "nowm", "Önerilen"));
                    qs.put(qOpt("Klasik",      "wm",   "Filigranlı"));
                } else if ("ig".equals(platform)) {
                    qs.put(qOpt("MP4 · HD",   "hd",   "Yüksek"));
                    qs.put(qOpt("MP4 · SD",   "sd",   "Düşük"));
                } else if ("pin".equals(platform)) {
                    qs.put(qOpt("MP4 · best", "best", "En iyi"));
                } else {
                    qs.put(qOpt("MP4", "best", ""));
                }

                JSObject r = new JSObject();
                r.put("platform", platform);
                r.put("platformLabel", platformLabel(platform));
                r.put("title", title.isEmpty() ? "Video" : decodeHtml(title));
                r.put("author", decodeHtml(author));
                r.put("description", decodeHtml(desc));
                r.put("thumb", thumb);
                r.put("duration", 0);
                r.put("url", url);
                r.put("qualities", qs);
                host.emitResult(id, true, null, r);
            } catch (Throwable t) {
                host.emitResult(id, false, "fetch failed: " + t.getMessage(), null);
            }
        }).start();
    }

    private JSONObject qOpt(String label, String id, String size) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", id); o.put("label", label); o.put("size", size); o.put("note", "");
        return o;
    }

    private String platformLabel(String p) {
        switch (p) {
            case "yt": return "YouTube";
            case "ig": return "Instagram";
            case "tt": return "TikTok";
            case "pin": return "Pinterest";
            default: return "Video";
        }
    }

    private String detectPlatform(String url) {
        if (url == null) return "other";
        if (url.contains("youtube.com") || url.contains("youtu.be")) return "yt";
        if (url.contains("instagram.com") || url.contains("instagr.am")) return "ig";
        if (url.contains("tiktok.com")) return "tt";
        if (url.contains("pinterest.com") || url.contains("pin.it")) return "pin";
        return "other";
    }

    /* ============== DOWNLOAD ============== */
    private void doDownload(JSONObject args, String id, MainActivity host) {
        String url = args.optString("url", null);
        String title = args.optString("title", "video");
        String platform = args.optString("platform", "");
        String quality = args.optString("quality", "best");
        JSONArray directUrls = args.optJSONArray("direct_urls");
        if (url == null || url.isEmpty()) { host.emitResult(id, false, "url required", null); return; }

        // Permission check for legacy storage
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(activity, android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                host.emitResult(id, false, "Depolama izni gerekli. Lütfen ayarlardan izin verin.", null);
                return;
            }
        }

        progressCallbackId = id;
        emitProgress(host, "progress", 5, "Video linki çözülüyor…");

        new Thread(() -> {
            try {
                String mediaUrl = null;
                String ext = ".mp4";

                // 1) Direct URLs from backend (if any)
                if (directUrls != null && directUrls.length() > 0) {
                    mediaUrl = directUrls.optString(0, null);
                }

                // 2) Backend proxy (single endpoint that streams)
                if (mediaUrl == null && !backendUrl.isEmpty()) {
                    try {
                        emitProgress(host, "log", -1, "Backend üzerinden çözülüyor…");
                        String backendResp = httpGetWithAuth(backendUrl + "/info?url=" + java.net.URLEncoder.encode(url, "UTF-8"));
                        if (backendResp != null && backendResp.startsWith("{")) {
                            JSONObject j = new JSONObject(backendResp);
                            JSONArray d = j.optJSONArray("direct_urls");
                            if (d != null && d.length() > 0) mediaUrl = d.optString(0);
                        }
                    } catch (Throwable t) {
                        log("backend download-info failed: " + t.getMessage());
                    }
                }

                // 3) Backend stream proxy (last resort — server streams bytes)
                if (mediaUrl == null && !backendUrl.isEmpty()) {
                    try {
                        emitProgress(host, "progress", 10, "Backend stream başlatılıyor…");
                        String streamUrl = backendUrl + "/download?url=" + java.net.URLEncoder.encode(url, "UTF-8");
                        if (quality != null && !quality.isEmpty() && !"best".equalsIgnoreCase(quality)) {
                            streamUrl += "&format=" + java.net.URLEncoder.encode(quality, "UTF-8");
                        }
                        JSObject res = doDownloadEnqueue(streamUrl, title, ".mp4", host);
                        host.emitResult(id, true, null, res);
                        return;
                    } catch (Throwable t) {
                        log("backend stream failed: " + t.getMessage());
                    }
                }

                // 4) Local scraping (last resort)
                if (mediaUrl == null) {
                    emitProgress(host, "log", -1, "Yerel çözümleme deneniyor…");
                    mediaUrl = resolveDirectMedia(url, platform, quality);
                }

                if (mediaUrl == null) {
                    host.emitResult(id, false,
                        "Video linki çözülemedi. Backend ayarlanmamış veya platform korumalı.\nAyarlar → Backend URL ekleyin.",
                        null);
                    return;
                }

                ext = guessExt(mediaUrl);
                emitProgress(host, "progress", 15, "İndirme başlatılıyor…");
                JSObject res = doDownloadEnqueue(mediaUrl, title, ext, host);
                host.emitResult(id, true, null, res);
            } catch (Throwable t) {
                host.emitResult(id, false, "İndirme hatası: " + t.getMessage(), null);
            }
        }).start();
    }

    private void emitProgress(MainActivity host, String type, int pct, String text) {
        if (progressCallbackId != null) host.emitProgress(progressCallbackId, type, pct, text);
    }

    /* ============ MEDIA RESOLUTION ============
     * Best-effort heuristics. Real apps use a backend with yt-dlp; these
     * cover the most common public page formats. */

    private String resolveDirectMedia(String pageUrl, String platform, String quality) throws Exception {
        if ("yt".equals(platform)) {
            // YouTube requires sign-in / SABR for most formats now.
            // Try to find a video info URL in the page, otherwise fall back to a storyboard hint.
            String html = httpGet(pageUrl, null);
            // Try progressive URLs (may be 360p without auth)
            Matcher m = Pattern.compile("\"url\"\\s*:\\s*\"(https?://[^\"]+googlevideo\\.com[^\"]+)\"").matcher(html);
            while (m.find()) {
                String u = m.group(1).replace("\\u0026", "&");
                if (u.contains("videoplayback") && u.contains("mime=video")) return u;
            }
            // Look for videoId and attempt a simple info page
            Matcher vid = Pattern.compile("\"videoId\"\\s*:\\s*\"([^\"]+)\"").matcher(html);
            if (vid.find()) {
                String v = vid.group(1);
                String info = httpGet("https://www.youtube.com/get_video_info?video_id=" + v + "&el=embedded", null);
                Matcher u = Pattern.compile("url=([^&]+)").matcher(info);
                while (u.find()) {
                    try {
                        String dec = java.net.URLDecoder.decode(u.group(1), "UTF-8");
                        if (dec.contains("googlevideo.com")) return dec;
                    } catch (Exception ignored) {}
                }
            }
            return null;
        }
        if ("tt".equals(platform)) {
            String html = httpGet(pageUrl, "https://www.tiktok.com/");
            // Try playAddr (no watermark preferred) and downloadAddr
            Matcher m = Pattern.compile("\"playAddr\"\\s*:\\s*\"(https?://[^\"]+)\"").matcher(html);
            if (m.find()) return unescapeJson(m.group(1));
            m = Pattern.compile("\"downloadAddr\"\\s*:\\s*\"(https?://[^\"]+)\"").matcher(html);
            if (m.find()) return unescapeJson(m.group(1));
            m = Pattern.compile("\"src\"\\s*:\\s*\"(https?://v[0-9]+-cdn\\.tiktok\\.com[^\"]+)\"").matcher(html);
            if (m.find()) return unescapeJson(m.group(1));
            return null;
        }
        if ("ig".equals(platform)) {
            String html = httpGet(pageUrl, null);
            Matcher m = Pattern.compile("\"video_url\"\\s*:\\s*\"(https?://[^\"]+)\"").matcher(html);
            if (m.find()) return unescapeJson(m.group(1));
            m = Pattern.compile("\"contentUrl\"\\s*:\\s*\"(https?://[^\"]+\\.mp4[^\"]*)\"").matcher(html);
            if (m.find()) return unescapeJson(m.group(1));
            m = Pattern.compile("\"video_versions\"\\s*:\\s*\\[\\s*\\{\\s*\"url\"\\s*:\\s*\"(https?://[^\"]+)\"").matcher(html);
            if (m.find()) return unescapeJson(m.group(1));
            return null;
        }
        if ("pin".equals(platform)) {
            String html = httpGet(pageUrl, null);
            Matcher m = Pattern.compile("\"video_list\"\\s*:\\s*(\\{[^}]+\\})").matcher(html);
            if (m.find()) {
                String block = m.group(1);
                Matcher u = Pattern.compile("\"url\"\\s*:\\s*\"(https?://[^\"]+\\.mp4[^\"]*)\"").matcher(block);
                if (u.find()) return unescapeJson(u.group(1));
            }
            m = Pattern.compile("\"videos\"\\s*:\\s*\\{[\\s\\S]*?\"url\"\\s*:\\s*\"(https?://v\\.pinimg\\.com[^\"]+)\"").matcher(html);
            if (m.find()) return unescapeJson(m.group(1));
            return null;
        }
        return null;
    }

    private String unescapeJson(String s) {
        return s.replace("\\u002F", "/").replace("\\/", "/").replace("\\u0026", "&").replace("\\u003F", "?");
    }

    private String guessExt(String url) {
        String low = url.toLowerCase();
        if (low.contains(".mp4")) return ".mp4";
        if (low.contains(".webm")) return ".webm";
        if (low.contains(".m3u8")) return ".mp4"; // HLS, may not work via DownloadManager directly
        return ".mp4";
    }

    /* ============== DownloadManager ============== */
    private JSObject doDownloadEnqueue(String mediaUrl, String title, String ext, MainActivity host) throws Exception {
        DownloadManager.Request req = new DownloadManager.Request(Uri.parse(mediaUrl));
        req.setTitle(safeName(title));
        req.setDescription("Grabber ile indiriliyor");
        req.setMimeType("video/mp4");
        req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        req.setAllowedOverMetered(true);
        req.setAllowedOverRoaming(true);

        // Determine output directory
        File outDir;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Use scoped storage via getExternalFilesDir on app sandbox OR public Movies dir
            outDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Grabber");
        } else {
            outDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Grabber");
        }
        if (!outDir.exists()) outDir.mkdirs();
        String filename = safeName(title) + ext;
        File outFile = new File(outDir, filename);
        req.setDestinationUri(Uri.fromFile(outFile));

        // Add platform-specific referers / UA
        if (mediaUrl.contains("tiktok") || mediaUrl.contains("instagram") || mediaUrl.contains("cdninstagram") || mediaUrl.contains("tiktokcdn") || mediaUrl.contains("fbcdn")) {
            req.addRequestHeader("Referer", "https://www.tiktok.com/");
            req.addRequestHeader("User-Agent", USER_AGENT);
        }

        DownloadManager dm = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) throw new RuntimeException("DownloadManager unavailable");
        long dlId = dm.enqueue(req);

        // Poll for completion (basic progress)
        int lastPct = -1;
        while (true) {
            DownloadManager.Query q = new DownloadManager.Query().setFilterById(dlId);
            Cursor c = dm.query(q);
            if (c != null && c.moveToFirst()) {
                int status = c.getInt(c.getColumnIndex(DownloadManager.COLUMN_STATUS));
                long total = c.getLong(c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                long sofar = c.getLong(c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                if (total > 0) {
                    int pct = (int) (sofar * 100 / total);
                    if (pct != lastPct) {
                        lastPct = pct;
                        int display = Math.max(15, pct);
                        emitProgress(host, "progress", display,
                                "İndiriliyor: %" + pct + " (" + humanSize(sofar) + " / " + humanSize(total) + ")");
                    }
                }
                if (status == DownloadManager.STATUS_SUCCESSFUL) { c.close(); break; }
                if (status == DownloadManager.STATUS_FAILED) {
                    int reason = c.getInt(c.getColumnIndex(DownloadManager.COLUMN_REASON));
                    c.close();
                    throw new RuntimeException("İndirme başarısız (kod " + reason + ")");
                }
                c.close();
            }
            try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }

        // Notify media scanner so file shows in gallery
        try {
            MediaScannerConnection.scanFile(activity, new String[]{outFile.getAbsolutePath()},
                    new String[]{"video/mp4"}, null);
        } catch (Exception ignored) {}

        JSObject r = new JSObject();
        r.put("ok", true);
        r.put("path", outFile.getAbsolutePath());
        r.put("location", "Movies/Grabber");
        r.put("size", outFile.length());
        r.put("message", "Galeriye kaydedildi");
        return r;
    }

    /* ============== OTHER METHODS ============== */
    private void doShare(JSONObject args, String id, MainActivity host) {
        String path = args.optString("path", null);
        if (path == null) { host.emitResult(id, false, "path required", null); return; }
        try {
            File f = new File(path);
            Uri u = Uri.fromFile(f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("video/*");
            i.putExtra(Intent.EXTRA_STREAM, u);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(i, "Paylaş");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(chooser);
            JSObject r = new JSObject(); r.put("ok", true); host.emitResult(id, true, null, r);
        } catch (Throwable t) {
            host.emitResult(id, false, t.getMessage(), null);
        }
    }

    private void doShareUrl(JSONObject args, String id, MainActivity host) {
        String url = args.optString("url", null);
        if (url == null) { host.emitResult(id, false, "url required", null); return; }
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, url);
            activity.startActivity(Intent.createChooser(i, "Paylaş").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            JSObject r = new JSObject(); r.put("ok", true); host.emitResult(id, true, null, r);
        } catch (Throwable t) {
            host.emitResult(id, false, t.getMessage(), null);
        }
    }

    private void doDeleteFile(JSONObject args, String id, MainActivity host) {
        String path = args.optString("path", null);
        if (path == null) { host.emitResult(id, false, "path required", null); return; }
        File f = new File(path);
        boolean ok = f.exists() && f.delete();
        JSObject r = new JSObject(); r.put("ok", ok); host.emitResult(id, true, null, r);
    }

    private void doGetClipboard(JSONObject args, String id, MainActivity host) {
        ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        String txt = "";
        if (cm != null && cm.getPrimaryClip() != null) {
            txt = cm.getPrimaryClip().getItemAt(0).coerceToText(activity).toString();
        }
        JSObject r = new JSObject(); r.put("text", txt); host.emitResult(id, true, null, r);
    }

    private void doSetClipboard(JSONObject args, String id, MainActivity host) {
        String text = args.optString("text", "");
        ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Grabber", text));
        JSObject r = new JSObject(); r.put("ok", true); host.emitResult(id, true, null, r);
    }

    /* ============== HELPERS ============== */
    private String safeName(String s) {
        if (s == null || s.isEmpty()) return "grabber_" + System.currentTimeMillis();
        String clean = s.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return clean.substring(0, Math.min(80, clean.length()));
    }

    private String humanSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024*1024) return (b/1024) + " KB";
        if (b < 1024L*1024L*1024L) return (b/1024/1024) + " MB";
        return String.format("%.2f GB", b/1024.0/1024/1024);
    }

    private String httpGet(String urlStr, String referer) throws Exception {
        URL u = new URL(urlStr);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("GET");
        c.setRequestProperty("User-Agent", USER_AGENT);
        if (referer != null) c.setRequestProperty("Referer", referer);
        c.setRequestProperty("Accept-Language", "tr-TR,tr;q=0.9,en;q=0.8");
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        int code = c.getResponseCode();
        InputStream is = (code >= 200 && code < 400) ? c.getInputStream() : c.getErrorStream();
        if (is == null) return "";
        BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        int n;
        while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
        br.close();
        return sb.toString();
    }

    /** GET with optional Authorization header (for backend) */
    private String httpGetWithAuth(String urlStr) throws Exception {
        URL u = new URL(urlStr);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("GET");
        c.setRequestProperty("User-Agent", USER_AGENT);
        if (!backendKey.isEmpty()) {
            c.setRequestProperty("Authorization", "Bearer " + backendKey);
            c.setRequestProperty("X-Api-Key", backendKey);
        }
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        int code = c.getResponseCode();
        InputStream is = (code >= 200 && code < 400) ? c.getInputStream() : c.getErrorStream();
        if (is == null) return "";
        BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        int n;
        while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
        br.close();
        return sb.toString();
    }

    /** POST JSON with optional Authorization header */
    private String httpPostJson(String urlStr, String jsonBody) throws Exception {
        URL u = new URL(urlStr);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("POST");
        c.setRequestProperty("User-Agent", USER_AGENT);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        if (!backendKey.isEmpty()) {
            c.setRequestProperty("Authorization", "Bearer " + backendKey);
            c.setRequestProperty("X-Api-Key", backendKey);
        }
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        try (java.io.OutputStream os = c.getOutputStream()) {
            os.write(jsonBody.getBytes("UTF-8"));
            os.flush();
        }
        int code = c.getResponseCode();
        InputStream is = (code >= 200 && code < 400) ? c.getInputStream() : c.getErrorStream();
        if (is == null) return "";
        BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        int n;
        while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
        br.close();
        return sb.toString();
    }

    private static String jsonEscape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static void log(String msg) {
        android.util.Log.d("GrabberBridge", msg);
    }

    private String matchFirst(String s, String regex) {
        Matcher m = Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(s);
        return m.find() ? m.group(1) : "";
    }

    private String decodeHtml(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'");
    }
}
