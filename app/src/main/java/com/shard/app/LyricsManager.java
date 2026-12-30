package com.shard.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public final class LyricsManager {
    private static final LyricsManager INSTANCE = new LyricsManager();
    private static final Pattern LRC_TIME = Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:\\.(\\d{1,3}))?\\]");

    public static LyricsManager getInstance() {
        return INSTANCE;
    }

    private LyricsManager() {
    }

    private File getCacheDir(Context ctx) {
        File dir = new File(ctx.getApplicationContext().getFilesDir(), "lyrics");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private String hashKey(String artist, String title) {
        try {
            String raw = (artist != null ? artist.trim().toLowerCase() : "") + "|" + (title != null ? title.trim().toLowerCase() : "");
            byte[] d = MessageDigest.getInstance("SHA-1").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12 && i < d.length; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf((artist + "|" + title).hashCode());
        }
    }

    public JSONObject getLyrics(Context ctx, String title, String artist, String album, int durationSec, long mediaId) {
        String cleanTitle = title != null ? title.trim() : "";
        String cleanArtist = (artist != null && !ShardYtEngine.isUnknownText(artist)) ? artist.trim() : "";
        String cleanAlbum = (album != null && !ShardYtEngine.isUnknownText(album)) ? album.trim() : "";

        if (cleanTitle.isEmpty()) {
            return emptyResult();
        }

        // 1. Сначала пробуем локальный .lrc рядом с аудиофайлом
        if (mediaId > 0) {
            String localLrc = findSidecarLrc(ctx, mediaId);
            if (localLrc != null && !localLrc.trim().isEmpty()) {
                return buildResponseFromRaw(localLrc, null);
            }
        }

        // 2. Проверяем кэш на диске
        String key = hashKey(cleanArtist, cleanTitle);
        File cacheFile = new File(getCacheDir(ctx), key + ".json");
        JSONObject cached = readJsonFile(cacheFile);
        if (cached != null) return cached;

        // 3. Запрашиваем lrclib.net (сначала точный /api/get, потом /api/search)
        OkHttpClient client = ShardYtEngine.getInstance().getHttpClient();
        JSONObject fetched = fetchFromLrclibGet(client, cleanTitle, cleanArtist, cleanAlbum, durationSec);
        if (fetched == null) {
            fetched = fetchFromLrclibSearch(client, cleanTitle, cleanArtist, durationSec);
        }

        if (fetched != null) {
            writeJsonFile(cacheFile, fetched);
            return fetched;
        }
        return emptyResult();
    }

    private JSONObject emptyResult() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("found", false);
            o.put("synced", false);
            o.put("lines", new JSONArray());
        } catch (Exception ignored) {
        }
        return o;
    }

    private String findSidecarLrc(Context ctx, long mediaId) {
        ContentResolver cr = ctx.getContentResolver();
        Uri uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        try (Cursor c = cr.query(uri, new String[]{MediaStore.Audio.Media.DATA},
                MediaStore.Audio.Media._ID + "=?", new String[]{String.valueOf(mediaId)}, null)) {
            if (c != null && c.moveToFirst()) {
                String path = c.getString(0);
                if (path != null && path.contains(".")) {
                    String lrcPath = path.substring(0, path.lastIndexOf('.')) + ".lrc";
                    File f = new File(lrcPath);
                    if (f.exists() && f.isFile() && f.length() > 10 && f.length() < 512 * 1024) {
                        try (FileInputStream fis = new FileInputStream(f);
                             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                            byte[] buf = new byte[4096];
                            int n;
                            while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
                            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private JSONObject fetchFromLrclibGet(OkHttpClient client, String title, String artist, String album, int durSec) {
        if (artist.isEmpty()) return null;
        try {
            StringBuilder url = new StringBuilder("https://lrclib.net/api/get?track_name=")
                    .append(enc(title))
                    .append("&artist_name=").append(enc(artist));
            if (!album.isEmpty()) url.append("&album_name=").append(enc(album));
            if (durSec > 0) url.append("&duration=").append(durSec);

            Request req = new Request.Builder()
                    .url(url.toString())
                    .header("User-Agent", "shard/1.0 (Android)")
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) return null;
                JSONObject obj = new JSONObject(resp.body().string());
                return parseLrclibObject(obj);
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private JSONObject fetchFromLrclibSearch(OkHttpClient client, String title, String artist, int durSec) {
        try {
            String q = artist.isEmpty() ? title : (artist + " " + title);
            String url = "https://lrclib.net/api/search?q=" + enc(q);
            Request req = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "shard/1.0 (Android)")
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) return null;
                JSONArray arr = new JSONArray(resp.body().string());
                if (arr.length() == 0) return null;

                JSONObject best = null;
                int bestScore = Integer.MIN_VALUE;
                for (int i = 0; i < Math.min(arr.length(), 10); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    String synced = item.optString("syncedLyrics", "");
                    String plain = item.optString("plainLyrics", "");
                    if (synced.trim().isEmpty() && plain.trim().isEmpty()) continue;

                    int score = synced.trim().isEmpty() ? 10 : 50;
                    int itemDur = item.optInt("duration", 0);
                    if (durSec > 0 && itemDur > 0) {
                        int diff = Math.abs(durSec - itemDur);
                        if (diff <= 3) score += 30;
                        else if (diff <= 8) score += 15;
                        else if (diff > 25) score -= 25;
                    }
                    if (score > bestScore) {
                        bestScore = score;
                        best = item;
                    }
                }
                return best != null ? parseLrclibObject(best) : null;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private JSONObject parseLrclibObject(JSONObject obj) {
        if (obj == null) return null;
        String synced = obj.optString("syncedLyrics", "");
        String plain = obj.optString("plainLyrics", "");
        if ("null".equals(synced)) synced = "";
        if ("null".equals(plain)) plain = "";
        if (synced.trim().isEmpty() && plain.trim().isEmpty()) return null;
        return buildResponseFromRaw(synced, plain);
    }

    private JSONObject buildResponseFromRaw(String syncedRaw, String plainRaw) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            if (syncedRaw != null && !syncedRaw.trim().isEmpty()) {
                List<double[]> times = new ArrayList<>();
                List<String> texts = new ArrayList<>();
                String[] rawLines = syncedRaw.split("\\r?\\n");
                for (String rawLine : rawLines) {
                    Matcher m = LRC_TIME.matcher(rawLine);
                    List<Double> lineTimes = new ArrayList<>();
                    int lastEnd = 0;
                    while (m.find()) {
                        int min = Integer.parseInt(m.group(1));
                        int sec = Integer.parseInt(m.group(2));
                        String frac = m.group(3);
                        double fracSec = 0.0;
                        if (frac != null && !frac.isEmpty()) {
                            fracSec = Integer.parseInt(frac) / (frac.length() == 3 ? 1000.0 : (frac.length() == 2 ? 100.0 : 10.0));
                        }
                        lineTimes.add(min * 60.0 + sec + fracSec);
                        lastEnd = m.end();
                    }
                    if (!lineTimes.isEmpty()) {
                        String text = rawLine.substring(lastEnd).trim();
                        for (double t : lineTimes) {
                            times.add(new double[]{t, texts.size()});
                            texts.add(text);
                        }
                    }
                }
                if (!times.isEmpty()) {
                    Collections.sort(times, Comparator.comparingDouble(a -> a[0]));
                    JSONArray linesArr = new JSONArray();
                    for (double[] pair : times) {
                        String txt = texts.get((int) pair[1]);
                        if (txt.isEmpty()) continue;
                        JSONObject lo = new JSONObject();
                        lo.put("time", pair[0]);
                        lo.put("text", txt);
                        linesArr.put(lo);
                    }
                    if (linesArr.length() > 0) {
                        out.put("found", true);
                        out.put("synced", true);
                        out.put("lines", linesArr);
                        return out;
                    }
                }
            }

            String src = (plainRaw != null && !plainRaw.trim().isEmpty()) ? plainRaw : syncedRaw;
            JSONArray linesArr = new JSONArray();
            if (src != null) {
                for (String ln : src.split("\\r?\\n")) {
                    String clean = LRC_TIME.matcher(ln).replaceAll("").trim();
                    JSONObject lo = new JSONObject();
                    lo.put("time", -1);
                    lo.put("text", clean);
                    linesArr.put(lo);
                }
            }
            out.put("found", linesArr.length() > 0);
            out.put("synced", false);
            out.put("lines", linesArr);
            return out;
        } catch (Exception e) {
            return emptyResult();
        }
    }

    private JSONObject readJsonFile(File f) {
        if (f == null || !f.exists() || f.length() <= 0) return null;
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
            return new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void writeJsonFile(File f, JSONObject obj) {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            fos.flush();
        } catch (Throwable ignored) {
        }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }
}


