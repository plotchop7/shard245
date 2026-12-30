package com.shard.app;

import android.Manifest;
import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.animation.PathInterpolator;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class MainActivity extends Activity {
    private static final String VIRTUAL_HOST = "shard.local";
    private static final int REQ_PERMS = 1001;

    private WebView webView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int lastSeenDownloadSeq = 0;
    private boolean currentBarsInverted = false;
    private int currentBarsColor = Color.BLACK;
    private ValueAnimator barsColorAnimator = null;
    private boolean backCallbackRegistered = false;
    private Object backCallbackObj = null;
    private float lastBackProgressSent = -1f;

    private final ShardPlaybackService.Callback playbackCallback = new ShardPlaybackService.Callback() {
        @Override
        public void onPositionTick(boolean playing, double posSec, double durSec, boolean loading) {
            evalJs("window.onShardPlaybackTick && window.onShardPlaybackTick("
                    + playing + "," + posSec + "," + durSec + "," + loading + ")");
        }

        @Override
        public void onStateSnapshot(String snapshotJson) {
            String b64 = Base64.encodeToString(snapshotJson.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            evalJs("window.onShardPlaybackSnapshotB64 && window.onShardPlaybackSnapshotB64('" + b64 + "')");
        }

        @Override
        public void onError(String message) {
            String b64 = Base64.encodeToString((message != null ? message : "Ошибка").getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            evalJs("window.onShardPlaybackErrorB64 && window.onShardPlaybackErrorB64('" + b64 + "')");
        }
    };

    private final ShardDownloadService.Listener downloadListener = new ShardDownloadService.Listener() {
        @Override
        public void onDownloadStateChanged(String snapshotJson) {
            String b64 = Base64.encodeToString(snapshotJson.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            evalJs("window.onShardDownloadUpdateB64 && window.onShardDownloadUpdateB64('" + b64 + "')");
        }

        @Override
        public void onTrackDownloaded(String trackJson) {
            lastSeenDownloadSeq = ShardDownloadService.getCompletedSeq();
            String b64 = Base64.encodeToString(trackJson.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            evalJs("window.onShardTrackDownloadedB64 && window.onShardTrackDownloadedB64('" + b64 + "')");
        }
    };

    private void showCrashScreen(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        final String trace = "SHARD CRASH:\n\n" + sw.toString();
        mainHandler.post(() -> {
            try {
                ScrollView scroll = new ScrollView(this);
                scroll.setBackgroundColor(Color.BLACK);
                TextView tv = new TextView(this);
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(12);
                tv.setPadding(32, 64, 32, 64);
                tv.setTextIsSelectable(true);
                tv.setText(trace);
                scroll.addView(tv);
                setContentView(scroll);
            } catch (Throwable ignored) {
            }
        });
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            ShardPlaybackService.setCallback(playbackCallback);
            ShardDownloadService.setListener(downloadListener);
            lastSeenDownloadSeq = ShardDownloadService.getCompletedSeq();
            ShardYtEngine.getInstance().ensureShardFolder();

            try {
                startService(new Intent(this, ShardPlaybackService.class)
                        .setAction(ShardPlaybackService.ACTION_RESTORE));
            } catch (Throwable ignored) {
            }

            webView = new WebView(this);
            webView.setBackgroundColor(Color.BLACK);
            webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
            webView.setVerticalScrollBarEnabled(false);
            webView.setHorizontalScrollBarEnabled(false);

            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setDatabaseEnabled(true);
            settings.setMediaPlaybackRequiresUserGesture(false);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setTextZoom(100);
            settings.setSupportZoom(false);
            settings.setBuiltInZoomControls(false);

            webView.addJavascriptInterface(new ShardBridge(), "ShardNative");
            webView.setWebViewClient(new ShardWebViewClient());
            setContentView(webView);
            setupSystemBars();
            webView.loadUrl("https://" + VIRTUAL_HOST + "/index.html");
        } catch (Throwable t) {
            showCrashScreen(t);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ShardPlaybackService.setCallback(playbackCallback);
        ShardDownloadService.setListener(downloadListener);
        boolean hadBgDownloads = ShardDownloadService.getCompletedSeq() != lastSeenDownloadSeq;
        lastSeenDownloadSeq = ShardDownloadService.getCompletedSeq();
        evalJs("window.onShardAppResume && window.onShardAppResume(" + hadBgDownloads + ")");
    }

    private void setupSystemBars() {
        applySystemBarsInverted(false, false);
    }

    private void applySystemBarAppearanceOnly(Window window, boolean lightIcons) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(true);
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    controller.setSystemBarsAppearance(lightIcons ? mask : 0, mask);
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                View decor = window.getDecorView();
                int flags = decor.getSystemUiVisibility();
                if (lightIcons) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                } else {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                }
                decor.setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {
        }
    }

    private void applySystemBarsInverted(boolean inverted, boolean animate) {
        try {
            Window window = getWindow();
            int targetColor = inverted ? Color.WHITE : Color.BLACK;
            currentBarsInverted = inverted;
            if (barsColorAnimator != null) {
                barsColorAnimator.cancel();
                barsColorAnimator = null;
            }
            if (!animate) {
                currentBarsColor = targetColor;
                window.setBackgroundDrawableResource(inverted ? android.R.color.white : android.R.color.black);
                window.setStatusBarColor(targetColor);
                window.setNavigationBarColor(targetColor);
                applySystemBarAppearanceOnly(window, inverted);
                return;
            }
            final int startColor = currentBarsColor;
            final boolean[] iconsFlipped = {false};
            ValueAnimator anim = ValueAnimator.ofObject(new ArgbEvaluator(), startColor, targetColor);
            anim.setDuration(760L);
            anim.setInterpolator(new PathInterpolator(0.16f, 1f, 0.3f, 1f));
            anim.addUpdateListener(a -> {
                try {
                    int col = (Integer) a.getAnimatedValue();
                    currentBarsColor = col;
                    window.setStatusBarColor(col);
                    window.setNavigationBarColor(col);
                    if (!iconsFlipped[0] && a.getAnimatedFraction() >= 0.42f) {
                        iconsFlipped[0] = true;
                        applySystemBarAppearanceOnly(window, inverted);
                        window.setBackgroundDrawableResource(inverted ? android.R.color.white : android.R.color.black);
                    }
                } catch (Throwable ignored) {
                }
            });
            barsColorAnimator = anim;
            anim.start();
        } catch (Throwable ignored) {
        }
    }

    private void updateBackCallbackRegistration(boolean canGoBack) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                Api34BackHelper.sync(this, canGoBack);
            } else if (Build.VERSION.SDK_INT == 33) {
                Api33BackHelper.sync(this, canGoBack);
            }
        } catch (Throwable ignored) {
        }
    }

    private static final class Api34BackHelper {
        static void sync(MainActivity act, boolean canGoBack) {
            if (canGoBack && !act.backCallbackRegistered) {
                if (act.backCallbackObj == null) {
                    act.backCallbackObj = new android.window.OnBackAnimationCallback() {
                        @Override
                        public void onBackStarted(android.window.BackEvent e) {
                            act.lastBackProgressSent = 0f;
                            int edge = e.getSwipeEdge() == android.window.BackEvent.EDGE_RIGHT ? 1 : 0;
                            act.evalJs("window.onShardBackStart && window.onShardBackStart(" + edge + "," + e.getTouchY() + ")");
                        }

                        @Override
                        public void onBackProgressed(android.window.BackEvent e) {
                            float p = Math.max(0f, Math.min(1f, e.getProgress()));
                            if (Math.abs(p - act.lastBackProgressSent) < 0.004f) return;
                            act.lastBackProgressSent = p;
                            int edge = e.getSwipeEdge() == android.window.BackEvent.EDGE_RIGHT ? 1 : 0;
                            act.evalJs("window.onShardBackProgress && window.onShardBackProgress(" + p + "," + edge + ")");
                        }

                        @Override
                        public void onBackInvoked() {
                            act.lastBackProgressSent = -1f;
                            act.evalJs("window.onShardBackCommit && window.onShardBackCommit()");
                        }

                        @Override
                        public void onBackCancelled() {
                            act.lastBackProgressSent = -1f;
                            act.evalJs("window.onShardBackCancel && window.onShardBackCancel()");
                        }
                    };
                }
                act.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        (android.window.OnBackInvokedCallback) act.backCallbackObj
                );
                act.backCallbackRegistered = true;
            } else if (!canGoBack && act.backCallbackRegistered && act.backCallbackObj != null) {
                act.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                        (android.window.OnBackInvokedCallback) act.backCallbackObj
                );
                act.backCallbackRegistered = false;
            }
        }
    }

    private static final class Api33BackHelper {
        static void sync(MainActivity act, boolean canGoBack) {
            if (canGoBack && !act.backCallbackRegistered) {
                if (act.backCallbackObj == null) {
                    act.backCallbackObj = (android.window.OnBackInvokedCallback) () ->
                            act.evalJs("window.handleAndroidBack && window.handleAndroidBack()");
                }
                act.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        (android.window.OnBackInvokedCallback) act.backCallbackObj
                );
                act.backCallbackRegistered = true;
            } else if (!canGoBack && act.backCallbackRegistered && act.backCallbackObj != null) {
                act.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                        (android.window.OnBackInvokedCallback) act.backCallbackObj
                );
                act.backCallbackRegistered = false;
            }
        }
    }

    private void evalJs(String script) {
        if (webView == null) return;
        mainHandler.post(() -> {
            if (webView != null) webView.evaluateJavascript(script, null);
        });
    }

    // --- ПРАВА И СКАНИРОВАНИЕ Music/shard ---

    private String getAudioPermissionName() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasAudioPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        return checkSelfPermission(getAudioPermissionName()) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestNeededPermissions() {
        List<String> perms = new ArrayList<>();
        if (!hasAudioPermission()) perms.add(getAudioPermissionName());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (perms.isEmpty()) {
            evalJs("window.onShardPermissionResult && window.onShardPermissionResult(true)");
        } else {
            requestPermissions(perms.toArray(new String[0]), REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            evalJs("window.onShardPermissionResult && window.onShardPermissionResult(" + hasAudioPermission() + ")");
        }
    }

    private String extractShardPlaylistFromRelPath(String relPath) {
        if (relPath == null) return null;
        String norm = relPath.replace('\\', '/');
        String low = norm.toLowerCase(Locale.ROOT);
        if (!low.startsWith("music/shard")) return null;
        if (low.equals("music/shard") || low.equals("music/shard/")) return "";
        if (!low.startsWith("music/shard/")) return null;
        String rest = norm.substring("music/shard/".length());
        while (rest.startsWith("/")) rest = rest.substring(1);
        while (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
        if (rest.isEmpty()) return "";
        int slash = rest.indexOf('/');
        return slash > 0 ? rest.substring(0, slash) : rest;
    }

    private String extractShardPlaylistFromFullPath(String fullPath) {
        if (fullPath == null) return null;
        String norm = fullPath.replace('\\', '/');
        String low = norm.toLowerCase(Locale.ROOT);
        int idx = low.indexOf("/music/shard/");
        if (idx < 0) return null;
        String rest = norm.substring(idx + "/music/shard/".length());
        int lastSlash = rest.lastIndexOf('/');
        if (lastSlash <= 0) return "";
        String subDir = rest.substring(0, lastSlash);
        int firstSlash = subDir.indexOf('/');
        return firstSlash > 0 ? subDir.substring(0, firstSlash) : subDir;
    }

    private JSONObject scanShardFolderSync() throws Exception {
        ShardYtEngine.getInstance().ensureShardFolder();
        JSONArray tracksArr = new JSONArray();
        Set<String> playlistsSet = new HashSet<>();

        try {
            File root = ShardYtEngine.getInstance().getRootMusicShardDir();
            File[] dirs = root.listFiles(File::isDirectory);
            if (dirs != null) {
                for (File d : dirs) {
                    String name = d.getName();
                    if (name != null && !name.startsWith(".")) playlistsSet.add(name);
                }
            }
        } catch (Throwable ignored) {
        }

        ContentResolver resolver = getContentResolver();
        Uri uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        List<String> projList = new ArrayList<>();
        projList.add(MediaStore.Audio.Media._ID);
        projList.add(MediaStore.Audio.Media.TITLE);
        projList.add(MediaStore.Audio.Media.ARTIST);
        projList.add(MediaStore.Audio.Media.ALBUM);
        projList.add(MediaStore.Audio.Media.ALBUM_ID);
        projList.add(MediaStore.Audio.Media.DURATION);
        projList.add(MediaStore.Audio.Media.DISPLAY_NAME);
        projList.add(MediaStore.Audio.Media.SIZE);
        projList.add(MediaStore.Audio.Media.DATE_ADDED);
        projList.add(MediaStore.Audio.Media.DATA);

        String selection;
        String[] selectionArgs;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projList.add(MediaStore.Audio.Media.RELATIVE_PATH);
            selection = MediaStore.Audio.Media.RELATIVE_PATH + " LIKE ? OR "
                    + MediaStore.Audio.Media.DATA + " LIKE ?";
            selectionArgs = new String[]{"music/shard%", "%/music/shard/%"};
        } else {
            selection = MediaStore.Audio.Media.DATA + " LIKE ?";
            selectionArgs = new String[]{"%/music/shard/%"};
        }

        String sortOrder = MediaStore.Audio.Media.DATE_ADDED + " DESC, " + MediaStore.Audio.Media._ID + " DESC";
        try (Cursor cursor = resolver.query(
                uri, projList.toArray(new String[0]), selection, selectionArgs, sortOrder
        )) {
            if (cursor != null) {
                int colId = cursor.getColumnIndex(MediaStore.Audio.Media._ID);
                int colTitle = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE);
                int colArtist = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST);
                int colAlbum = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM);
                int colAlbumId = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID);
                int colDur = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION);
                int colName = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME);
                int colSize = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE);
                int colAdded = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED);
                int colData = cursor.getColumnIndex(MediaStore.Audio.Media.DATA);
                int colRel = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH) : -1;

                while (cursor.moveToNext()) {
                    String playlist = null;
                    if (colRel >= 0) playlist = extractShardPlaylistFromRelPath(cursor.getString(colRel));
                    if (playlist == null && colData >= 0) playlist = extractShardPlaylistFromFullPath(cursor.getString(colData));
                    if (playlist == null) continue;

                    long size = colSize >= 0 ? cursor.getLong(colSize) : 0;
                    if (size <= 0) continue;

                    long id = colId >= 0 ? cursor.getLong(colId) : 0;
                    long albumId = colAlbumId >= 0 ? cursor.getLong(colAlbumId) : -1L;
                    long durMs = colDur >= 0 ? cursor.getLong(colDur) : 0;
                    String rawTitle = colTitle >= 0 ? cursor.getString(colTitle) : "";
                    String rawArtist = colArtist >= 0 ? cursor.getString(colArtist) : "";
                    String rawAlbum = colAlbum >= 0 ? cursor.getString(colAlbum) : "";
                    String displayName = colName >= 0 ? cursor.getString(colName) : "";
                    long addedSec = colAdded >= 0 ? cursor.getLong(colAdded) : 0;

                    if (!playlist.isEmpty()) playlistsSet.add(playlist);

                    ShardYtEngine.CleanedMeta meta = ShardYtEngine.cleanTrackMeta(
                            rawTitle, rawArtist, rawAlbum, displayName, playlist
                    );

                    JSONObject item = new JSONObject();
                    item.put("mediaId", id);
                    item.put("albumId", albumId);
                    item.put("title", meta.title);
                    item.put("artist", meta.artist);
                    item.put("album", meta.album);
                    item.put("playlist", playlist);
                    item.put("duration", durMs > 0 ? Math.max(1, (int) (durMs / 1000L)) : 0);
                    item.put("fileName", displayName != null ? displayName : ("track_" + id));
                    item.put("size", size);
                    item.put("addedAt", addedSec > 0 ? addedSec * 1000L : System.currentTimeMillis());
                    tracksArr.put(item);
                }
            }
        }

        List<String> sortedPls = new ArrayList<>(playlistsSet);
        Collections.sort(sortedPls, String.CASE_INSENSITIVE_ORDER);
        JSONArray plsArr = new JSONArray();
        for (String p : sortedPls) plsArr.put(p);

        JSONObject payload = new JSONObject();
        payload.put("ok", true);
        payload.put("playlists", plsArr);
        payload.put("tracks", tracksArr);
        return payload;
    }

    // --- ОТВЕТЫ WEBVIEW ---

    private WebResourceResponse jsonResponse(int status, String json) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Cache-Control", "no-store");
        byte[] body = (json != null ? json : "{}").getBytes(StandardCharsets.UTF_8);
        return new WebResourceResponse(
                "application/json",
                "UTF-8",
                status,
                status >= 200 && status < 300 ? "OK" : "Error",
                headers,
                new ByteArrayInputStream(body)
        );
    }

    private WebResourceResponse imageResponse(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            bytes = CoverArtManager.getInstance().getPlaceholderBytes();
        }
        String mime = (bytes.length > 4 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50)
                ? "image/png" : "image/jpeg";
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "public, max-age=86400");
        return new WebResourceResponse(mime, null, 200, "OK", headers, new ByteArrayInputStream(bytes));
    }

    private WebResourceResponse errorJson(int status, String msg) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("ok", false);
            obj.put("error", msg != null ? msg : "Ошибка");
            return jsonResponse(status, obj.toString());
        } catch (Exception e) {
            return jsonResponse(status, "{\"ok\":false,\"error\":\"Error\"}");
        }
    }

    private WebResourceResponse notFoundResponse() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null, new ByteArrayInputStream(new byte[0]));
    }

    private void startServiceSafe(Intent intent, boolean asForeground) {
        if (asForeground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            intent.putExtra("asForeground", true);
            startForegroundService(intent);
        } else {
            try {
                startService(intent);
            } catch (IllegalStateException ise) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    intent.putExtra("asForeground", true);
                    startForegroundService(intent);
                }
            }
        }
    }

    private long parseLongSafe(String s, long fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try { return Long.parseLong(s); } catch (Exception e) { return fallback; }
    }

    private int parseIntSafe(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try { return Integer.parseInt(s); } catch (Exception e) { return fallback; }
    }

    @Override
    public void onBackPressed() {
        if (webView == null) {
            moveTaskToBack(true);
            return;
        }
        webView.evaluateJavascript("window.handleAndroidBack ? window.handleAndroidBack() : false", value -> {
            if (!"true".equals(value)) moveTaskToBack(true);
        });
    }

    @Override
    protected void onDestroy() {
        updateBackCallbackRegistration(false);
        if (barsColorAnimator != null) {
            barsColorAnimator.cancel();
            barsColorAnimator = null;
        }
        ShardPlaybackService.setCallback(null);
        ShardDownloadService.setListener(null);
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private class ShardWebViewClient extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (uri == null || !VIRTUAL_HOST.equals(uri.getHost())) {
                return super.shouldInterceptRequest(view, request);
            }
            String path = uri.getPath();
            if (path == null || path.equals("/")) path = "/index.html";

            try {
                if (path.equals("/cover")) {
                    if ("1".equals(uri.getQueryParameter("ph"))) {
                        return imageResponse(CoverArtManager.getInstance().getPlaceholderBytes());
                    }
                    long mediaId = parseLongSafe(uri.getQueryParameter("mid"), -1L);
                    long albumId = parseLongSafe(uri.getQueryParameter("aid"), -1L);
                    String rid = uri.getQueryParameter("rid");
                    int sz = parseIntSafe(uri.getQueryParameter("sz"), 220);
                    byte[] img = CoverArtManager.getInstance().getLocalCoverBytes(
                            getApplicationContext(), mediaId, albumId, rid, sz);
                    return imageResponse(img);
                }
                if (path.equals("/rcover")) {
                    String u = uri.getQueryParameter("u");
                    int sz = parseIntSafe(uri.getQueryParameter("sz"), 240);
                    byte[] img = CoverArtManager.getInstance().getRemoteCoverBytes(
                            u, ShardYtEngine.getInstance().getHttpClient(), sz);
                    return imageResponse(img);
                }
                if (path.equals("/peaks")) {
                    long mediaId = parseLongSafe(uri.getQueryParameter("mid"), -1L);
                    return jsonResponse(200, WaveformExtractor.getInstance()
                            .getPeaksJson(getApplicationContext(), mediaId).toString());
                }
                if (path.equals("/lyrics")) {
                    String title = uri.getQueryParameter("title");
                    String artist = uri.getQueryParameter("artist");
                    String album = uri.getQueryParameter("album");
                    int dur = parseIntSafe(uri.getQueryParameter("dur"), 0);
                    long mid = parseLongSafe(uri.getQueryParameter("mid"), -1L);
                    return jsonResponse(200, LyricsManager.getInstance()
                            .getLyrics(getApplicationContext(), title, artist, album, dur, mid).toString());
                }
                if (path.equals("/library")) {
                    if (!hasAudioPermission()) {
                        return errorJson(403, "Нужно разрешение на доступ к аудиофайлам");
                    }
                    return jsonResponse(200, scanShardFolderSync().toString());
                }
                if (path.equals("/ytsearch")) {
                    String q = uri.getQueryParameter("q");
                    String kind = uri.getQueryParameter("kind");
                    String source = uri.getQueryParameter("source");
                    if (q == null || q.trim().isEmpty()) {
                        return jsonResponse(200, "{\"ok\":true,\"topAlbums\":[],\"items\":[],\"nextToken\":null}");
                    }
                    return jsonResponse(200, ShardYtEngine.getInstance().search(q, kind != null ? kind : "tracks", source).toString());
                }
                if (path.equals("/ytsearchmore")) {
                    return jsonResponse(200, ShardYtEngine.getInstance().searchMore(uri.getQueryParameter("token")).toString());
                }
                if (path.equals("/ytalbum")) {
                    String id = uri.getQueryParameter("id");
                    String src = uri.getQueryParameter("source");
                    if (id == null || id.trim().isEmpty()) return errorJson(400, "Пустой ID альбома");
                    return jsonResponse(200, ShardYtEngine.getInstance().fetchAlbum(id, src).toString());
                }
                if (path.equals("/ytartist")) {
                    String id = uri.getQueryParameter("id");
                    String src = uri.getQueryParameter("source");
                    if (id == null || id.trim().isEmpty()) return errorJson(400, "Пустой ID автора");
                    return jsonResponse(200, ShardYtEngine.getInstance().fetchArtist(id, uri.getQueryParameter("name"), src).toString());
                }
                if (path.equals("/ytartistmore")) {
                    return jsonResponse(200, ShardYtEngine.getInstance().fetchArtistMoreAlbums(uri.getQueryParameter("token")).toString());
                }
            } catch (Throwable t) {
                return errorJson(502, ShardYtEngine.safeMsg(t));
            }

            String assetPath = path.startsWith("/") ? path.substring(1) : path;
            if (assetPath.contains("..")) return notFoundResponse();

            try {
                InputStream is = getAssets().open(assetPath);
                String mime = "application/octet-stream";
                if (assetPath.endsWith(".html")) mime = "text/html";
                else if (assetPath.endsWith(".css")) mime = "text/css";
                else if (assetPath.endsWith(".js")) mime = "application/javascript";
                else if (assetPath.endsWith(".json")) mime = "application/json";
                else if (assetPath.endsWith(".svg")) mime = "image/svg+xml";
                else if (assetPath.endsWith(".png")) mime = "image/png";
                Map<String, String> headers = new HashMap<>();
                headers.put("Cache-Control", "no-store");
                return new WebResourceResponse(mime, "UTF-8", 200, "OK", headers, is);
            } catch (Exception e) {
                return notFoundResponse();
            }
        }
    }

    private class ShardBridge {
        @JavascriptInterface
        public boolean hasPermission() {
            return hasAudioPermission();
        }

        @JavascriptInterface
        public void requestPermission() {
            mainHandler.post(MainActivity.this::requestNeededPermissions);
        }

        @JavascriptInterface
        public void enqueueDownloads(String itemsJson) {
            ShardDownloadService.addPendingBatch(itemsJson != null ? itemsJson : "[]");
            Intent i = new Intent(MainActivity.this, ShardDownloadService.class)
                    .setAction(ShardDownloadService.ACTION_ENQUEUE);
            startServiceSafe(i, true);
        }

        @JavascriptInterface
        public void toggleDownloadPause() {
            Intent i = new Intent(MainActivity.this, ShardDownloadService.class)
                    .setAction(ShardDownloadService.ACTION_TOGGLE_PAUSE);
            startServiceSafe(i, true);
        }

        @JavascriptInterface
        public void cancelDownloads() {
            Intent i = new Intent(MainActivity.this, ShardDownloadService.class)
                    .setAction(ShardDownloadService.ACTION_CANCEL);
            startServiceSafe(i, false);
        }

        @JavascriptInterface
        public String getDownloadState() {
            return ShardDownloadService.getSnapshotJson();
        }

        @JavascriptInterface
        public void setQueue(String tracksJson, int startIndex, boolean autoplay, int forceShuffle, String queueSource) {
            List<ShardPlaybackService.TrackItem> list = new ArrayList<>();
            try {
                JSONArray arr = new JSONArray(tracksJson != null ? tracksJson : "[]");
                for (int i = 0; i < arr.length(); i++) {
                    ShardPlaybackService.TrackItem item = ShardPlaybackService.TrackItem.fromJson(arr.optJSONObject(i));
                    if (item != null) list.add(item);
                }
            } catch (Exception ignored) {
            }
            ShardPlaybackService.setPendingQueue(list, startIndex, autoplay, forceShuffle, queueSource);
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_SET_QUEUE);
            startServiceSafe(i, autoplay);
        }

        @JavascriptInterface
        public void syncLibrary(String libraryJson) {
            ShardPlaybackService.setPendingLibrarySync(libraryJson != null ? libraryJson : "{}");
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_SYNC_LIBRARY);
            startServiceSafe(i, false);
        }

        @JavascriptInterface
        public void setCanGoBack(boolean canGoBack) {
            mainHandler.post(() -> updateBackCallbackRegistration(canGoBack));
        }

        @JavascriptInterface
        public void jumpToQueueIndex(int index) {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_JUMP_TO)
                    .putExtra("index", index);
            startServiceSafe(i, true);
        }

        @JavascriptInterface
        public String getPlaybackState() {
            return ShardPlaybackService.getSnapshotJson(getApplicationContext());
        }

        @JavascriptInterface
        public String getQueueState() {
            return ShardPlaybackService.getQueueJson(getApplicationContext());
        }

        @JavascriptInterface
        public void setPlaying(boolean play) {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(play ? ShardPlaybackService.ACTION_PLAY : ShardPlaybackService.ACTION_PAUSE);
            startServiceSafe(i, play);
        }

        @JavascriptInterface
        public void cancelLoading() {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_CANCEL_LOAD);
            startServiceSafe(i, false);
        }

        @JavascriptInterface
        public void setSystemBarsInverted(boolean inverted) {
            mainHandler.post(() -> applySystemBarsInverted(inverted, true));
        }

        @JavascriptInterface
        public void nextTrack() {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_NEXT);
            startServiceSafe(i, true);
        }

        @JavascriptInterface
        public void prevTrack() {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_PREV);
            startServiceSafe(i, true);
        }

        @JavascriptInterface
        public void seekTo(int posMs) {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_SEEK)
                    .putExtra("posMs", posMs);
            startServiceSafe(i, false);
        }

        @JavascriptInterface
        public void setShuffle(boolean shuffle) {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_SET_SHUFFLE)
                    .putExtra("shuffle", shuffle);
            startServiceSafe(i, false);
        }

        @JavascriptInterface
        public void cycleRepeat() {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_CYCLE_REPEAT);
            startServiceSafe(i, false);
        }

        @JavascriptInterface
        public void haptic(int level) {
            mainHandler.post(() -> {
                if (webView == null) return;
                int effect = level >= 2
                        ? HapticFeedbackConstants.VIRTUAL_KEY
                        : HapticFeedbackConstants.CLOCK_TICK;
                webView.performHapticFeedback(effect, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
            });
        }
    }
}

