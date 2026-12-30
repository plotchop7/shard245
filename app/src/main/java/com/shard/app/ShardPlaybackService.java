package com.shard.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

public class ShardPlaybackService extends Service {
    public static final String CHANNEL_ID = "shard_playback_channel";
    public static final int NOTIF_ID = 701;
    private static final String STATE_FILE = "playback_state_v1.json";

    public static final String ACTION_RESTORE = "com.shard.app.RESTORE";
    public static final String ACTION_SET_QUEUE = "com.shard.app.SET_QUEUE";
    public static final String ACTION_JUMP_TO = "com.shard.app.JUMP_TO";
    public static final String ACTION_TOGGLE = "com.shard.app.TOGGLE";
    public static final String ACTION_PLAY = "com.shard.app.PLAY";
    public static final String ACTION_PAUSE = "com.shard.app.PAUSE";
    public static final String ACTION_NEXT = "com.shard.app.NEXT";
    public static final String ACTION_PREV = "com.shard.app.PREV";
    public static final String ACTION_SEEK = "com.shard.app.SEEK";
    public static final String ACTION_SET_SHUFFLE = "com.shard.app.SET_SHUFFLE";
    public static final String ACTION_TOGGLE_SHUFFLE = "com.shard.app.TOGGLE_SHUFFLE";
    public static final String ACTION_CYCLE_REPEAT = "com.shard.app.CYCLE_REPEAT";
    public static final String ACTION_STOP = "com.shard.app.STOP";
    public static final String ACTION_CANCEL_LOAD = "com.shard.app.CANCEL_LOAD";
    public static final String ACTION_SYNC_LIBRARY = "com.shard.app.SYNC_LIBRARY";

    // repeatMode: 0 = нет (обычная очередь), 1 = по кругу (текущий трек)
    public static final int REPEAT_OFF = 0;
    public static final int REPEAT_ONE = 1;

    public static final class TrackItem {
        public final String id;
        public final long mediaId;
        public final long albumId;
        public final String filePath;
        public final String remoteId;
        public final boolean isRemote;
        public final String source;
        public final String title;
        public final String artist;
        public final String album;
        public final String thumb;
        public final int duration;

        public TrackItem(
                String id, long mediaId, long albumId, String filePath, String remoteId,
                boolean isRemote, String source, String title, String artist, String album, String thumb, int duration
        ) {
            this.id = id != null ? id : "";
            this.mediaId = mediaId;
            this.albumId = albumId;
            this.filePath = filePath != null ? filePath : "";
            this.remoteId = remoteId != null ? remoteId : "";
            this.isRemote = isRemote;
            this.source = source != null ? source.trim() : "";
            this.title = (title != null && !title.trim().isEmpty()) ? title.trim() : "Без названия";
            this.artist = artist != null ? artist.trim() : "";
            this.album = album != null ? album.trim() : "";
            this.thumb = thumb != null ? thumb.trim() : "";
            this.duration = Math.max(0, duration);
        }

        public static TrackItem fromJson(JSONObject o) {
            if (o == null) return null;
            String id = o.optString("id", "");
            long mediaId = o.optLong("mediaId", -1L);
            long albumId = o.optLong("albumId", -1L);
            String filePath = o.optString("filePath", "");
            String remoteId = o.optString("remoteId", "");
            boolean isRemote = o.optBoolean("isRemote", mediaId <= 0 && filePath.isEmpty() && !remoteId.isEmpty());
            String source = o.optString("source", isRemote ? "ytm" : "");
            String title = o.optString("title", "Без названия");
            String artist = o.optString("artist", "");
            String album = o.optString("album", "");
            String thumb = o.optString("thumb", "");
            int duration = o.optInt("duration", 0);
            if (id.isEmpty()) {
                id = isRemote ? ("yt_" + remoteId) : ("m_" + mediaId);
            }
            return new TrackItem(id, mediaId, albumId, filePath, remoteId, isRemote, source, title, artist, album, thumb, duration);
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("mediaId", mediaId);
                o.put("albumId", albumId);
                o.put("filePath", filePath);
                o.put("remoteId", remoteId);
                o.put("isRemote", isRemote);
                o.put("source", source);
                o.put("title", title);
                o.put("artist", artist);
                o.put("album", album);
                o.put("thumb", thumb);
                o.put("duration", duration);
            } catch (Exception ignored) {
            }
            return o;
        }

        public String dedupSignature() {
            if (!remoteId.isEmpty()) return "r:" + remoteId;
            String normTitle = title.toLowerCase(Locale.ROOT)
                    .replaceAll("\\s*\\(\\d+\\)$", "")
                    .replaceAll("[^\\p{L}\\p{N}]+", "");
            String normArtist = artist.toLowerCase(Locale.ROOT)
                    .replaceAll("[^\\p{L}\\p{N}]+", "");
            if (!normTitle.isEmpty()) {
                return "t:" + normArtist + "|" + normTitle;
            }
            return "id:" + id;
        }
    }

    private static final class QueuePayload {
        final List<TrackItem> tracks;
        final int startIndex;
        final boolean autoplay;
        final int forceShuffle;
        final String queueSource;

        QueuePayload(List<TrackItem> tracks, int startIndex, boolean autoplay, int forceShuffle, String queueSource) {
            this.tracks = tracks;
            this.startIndex = startIndex;
            this.autoplay = autoplay;
            this.forceShuffle = forceShuffle;
            this.queueSource = queueSource != null ? queueSource : "custom";
        }
    }

    public interface Callback {
        void onPositionTick(boolean playing, double posSec, double durSec, boolean loading);
        void onStateSnapshot(String snapshotJson);
        void onError(String message);
    }

    private static volatile Callback callback;
    private static volatile ShardPlaybackService activeInstance;
    private static volatile String lastSnapshotJson =
            "{\"playing\":false,\"loading\":false,\"position\":0,\"duration\":0,\"shuffle\":false,\"repeatMode\":0,\"currentIndex\":-1,\"queueLength\":0,\"track\":null}";
    private static volatile String lastQueueJson = "{\"currentIndex\":-1,\"tracks\":[]}";
    private static final AtomicReference<QueuePayload> pendingQueue = new AtomicReference<>(null);
    private static final AtomicReference<String> pendingLibrarySync = new AtomicReference<>(null);

    public static void setCallback(Callback cb) {
        callback = cb;
    }

    public static void setPendingQueue(List<TrackItem> tracks, int startIndex, boolean autoplay, int forceShuffle) {
        setPendingQueue(tracks, startIndex, autoplay, forceShuffle, "custom");
    }

    public static void setPendingQueue(List<TrackItem> tracks, int startIndex, boolean autoplay, int forceShuffle, String queueSource) {
        pendingQueue.set(new QueuePayload(tracks != null ? tracks : Collections.emptyList(), startIndex, autoplay, forceShuffle, queueSource));
    }

    public static void setPendingLibrarySync(String libraryJson) {
        pendingLibrarySync.set(libraryJson != null ? libraryJson : "{}");
    }

    public static String getSnapshotJson(Context ctx) {
        if (activeInstance == null && ctx != null) {
            String persisted = readSavedSnapshotOnly(ctx);
            if (persisted != null) {
                lastSnapshotJson = persisted;
            }
        }
        return lastSnapshotJson;
    }

    public static String getQueueJson(Context ctx) {
        if (activeInstance == null && ctx != null) {
            readSavedSnapshotOnly(ctx);
        }
        return lastQueueJson;
    }

    public static void upgradeRemoteToLocal(String remoteId, TrackItem localTrack) {
        if (remoteId == null || remoteId.isEmpty() || localTrack == null) return;
        ShardPlaybackService svc = activeInstance;
        if (svc != null) {
            svc.handler.post(() -> svc.upgradeRemoteTrackInternal(remoteId, localTrack));
        }
    }

    private static String readSavedSnapshotOnly(Context ctx) {
        try {
            File f = new File(ctx.getApplicationContext().getFilesDir(), STATE_FILE);
            if (!f.exists() || f.length() <= 0) return null;
            byte[] data;
            try (FileInputStream fis = new FileInputStream(f);
                 ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
                data = baos.toByteArray();
            }
            JSONObject root = new JSONObject(new String(data, StandardCharsets.UTF_8));
            JSONArray qArr = root.optJSONArray("queue");
            int idx = root.optInt("currentIndex", -1);
            if (qArr == null || qArr.length() == 0) return null;
            if (idx < 0 || idx >= qArr.length()) idx = 0;
            JSONObject cur = qArr.optJSONObject(idx);
            if (cur == null) return null;

            JSONObject qOut = new JSONObject();
            qOut.put("currentIndex", idx);
            qOut.put("tracks", qArr);
            lastQueueJson = qOut.toString();

            JSONObject snap = new JSONObject();
            snap.put("playing", false);
            snap.put("loading", false);
            snap.put("position", Math.max(0, root.optInt("positionMs", 0)) / 1000.0);
            snap.put("duration", Math.max(0, cur.optInt("duration", 0)));
            snap.put("shuffle", root.optBoolean("shuffle", false));
            snap.put("repeatMode", root.optInt("repeatMode", REPEAT_OFF));
            snap.put("currentIndex", idx);
            snap.put("queueLength", qArr.length());
            snap.put("track", cur);
            return snap.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService resolveExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService releaseExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService coverExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService persistExecutor = Executors.newSingleThreadExecutor();

    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private WifiManager.WifiLock wifiLock;
    private boolean hasAudioFocus = false;
    private boolean pausedByTransientFocus = false;
    private boolean noisyRegistered = false;

    private MediaSession mediaSession;
    private MediaPlayer player;
    private boolean prepared = false;
    private boolean loadingStream = false;
    private boolean pendingPlay = false;
    private int pendingSeekMs = 0;
    private volatile int loadToken = 0;
    private long lastPersistTimeMs = 0L;
    private int prematureRetryCount = 0;
    private Runnable prepareWatchdog = null;

    private final List<TrackItem> originalQueue = new ArrayList<>();
    private final List<TrackItem> queue = new ArrayList<>();
    private int currentIndex = -1;
    private boolean shuffleOn = false;
    private int repeatMode = REPEAT_OFF;
    private String queueSource = "";

    private String currentTitle = "Ничего не играет";
    private String currentArtist = "";
    private String currentAlbum = "";
    private String currentSourceTag = "";
    private long currentDurationMs = 0;
    private Bitmap currentArtwork = null;
    private String currentArtworkTrackId = null;

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> handler.post(() -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            hasAudioFocus = false;
            pausedByTransientFocus = false;
            pauseInternal();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            hasAudioFocus = false;
            boolean wasPlaying = (player != null && prepared && player.isPlaying()) || loadingStream;
            pausedByTransientFocus = wasPlaying;
            pauseInternal();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            if (player != null && prepared) {
                try { player.setVolume(0.25f, 0.25f); } catch (Exception ignored) {}
            }
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            hasAudioFocus = true;
            if (player != null && prepared) {
                try { player.setVolume(1.0f, 1.0f); } catch (Exception ignored) {}
            }
            if (pausedByTransientFocus) {
                pausedByTransientFocus = false;
                playInternal();
            }
        }
    });

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                handler.post(() -> {
                    pausedByTransientFocus = false;
                    pauseInternal();
                });
            }
        }
    };

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (player != null && prepared && player.isPlaying()) {
                publishPositionTick(true);
                long now = System.currentTimeMillis();
                if (now - lastPersistTimeMs > 4000L) {
                    lastPersistTimeMs = now;
                    persistStateAsync();
                }
                handler.postDelayed(this, 250);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createChannel();

        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "shard:stream_wifi");
                wifiLock.setReferenceCounted(false);
            }
        } catch (Throwable ignored) {
        }

        try {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(noisyReceiver, filter);
            }
            noisyRegistered = true;
        } catch (Throwable ignored) {
        }

        mediaSession = new MediaSession(this, "ShardMediaSession");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                playInternal();
            }

            @Override
            public void onPause() {
                pausedByTransientFocus = false;
                pauseInternal();
            }

            @Override
            public void onSkipToNext() {
                playNextInternal(true);
            }

            @Override
            public void onSkipToPrevious() {
                playPrevInternal();
            }

            @Override
            public void onSeekTo(long pos) {
                seekInternal((int) pos);
            }

            @Override
            public void onCustomAction(String action, Bundle extras) {
                if (ACTION_TOGGLE_SHUFFLE.equals(action)) {
                    setShuffleInternal(!shuffleOn);
                } else if (ACTION_CYCLE_REPEAT.equals(action)) {
                    cycleRepeatInternal();
                }
            }
        });
        mediaSession.setActive(true);

        restoreStateFromDisk();
        resolveExecutor.execute(() -> {
            try { ShardYtEngine.getInstance().ensureInit(); } catch (Throwable ignored) {}
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_NOT_STICKY;

        if (intent.getBooleanExtra("asForeground", false)) {
            promoteToForegroundSafe(isCurrentlyPlaying() || loadingStream || ACTION_SET_QUEUE.equals(intent.getAction()));
        }

        String action = intent.getAction();
        switch (action) {
            case ACTION_RESTORE:
                publishSnapshot(isCurrentlyPlaying());
                break;
            case ACTION_SET_QUEUE: {
                QueuePayload payload = pendingQueue.getAndSet(null);
                if (payload != null) {
                    applyQueueAndPlay(payload);
                } else {
                    updateSessionAndNotification(isCurrentlyPlaying());
                }
                break;
            }
            case ACTION_JUMP_TO: {
                int idx = intent.getIntExtra("index", -1);
                if (idx >= 0 && idx < queue.size()) {
                    currentIndex = idx;
                    rebuildQueueJson();
                    loadCurrentTrack(0, true);
                }
                break;
            }
            case ACTION_TOGGLE:
                if (loadingStream) {
                    pausedByTransientFocus = false;
                    cancelLoadingInternal();
                } else if (isCurrentlyPlaying()) {
                    pausedByTransientFocus = false;
                    pauseInternal();
                } else {
                    playInternal();
                }
                break;
            case ACTION_CANCEL_LOAD:
                pausedByTransientFocus = false;
                cancelLoadingInternal();
                break;
            case ACTION_PLAY:
                playInternal();
                break;
            case ACTION_PAUSE:
                pausedByTransientFocus = false;
                pauseInternal();
                break;
            case ACTION_NEXT:
                playNextInternal(true);
                break;
            case ACTION_PREV:
                playPrevInternal();
                break;
            case ACTION_SEEK:
                seekInternal(intent.getIntExtra("posMs", 0));
                break;
            case ACTION_SET_SHUFFLE:
                setShuffleInternal(intent.getBooleanExtra("shuffle", false));
                break;
            case ACTION_TOGGLE_SHUFFLE:
                setShuffleInternal(!shuffleOn);
                break;
            case ACTION_CYCLE_REPEAT:
                cycleRepeatInternal();
                break;
            case ACTION_SYNC_LIBRARY: {
                String libJson = pendingLibrarySync.getAndSet(null);
                if (libJson != null) {
                    syncLibraryInternal(libJson);
                }
                break;
            }
            case ACTION_STOP:
                stopInternal();
                break;
        }
        return START_NOT_STICKY;
    }

    private void cycleRepeatInternal() {
        repeatMode = (repeatMode == REPEAT_OFF) ? REPEAT_ONE : REPEAT_OFF;
        persistStateAsync();
        boolean playing = isCurrentlyPlaying();
        updateSessionAndNotification(playing);
        publishSnapshot(playing);
    }

    // --- ПЕРСИСТЕНТНАЯ ПАМЯТЬ ОЧЕРЕДИ И ПОЗИЦИИ ---

    private void restoreStateFromDisk() {
        try {
            File f = new File(getApplicationContext().getFilesDir(), STATE_FILE);
            if (!f.exists() || f.length() <= 0) return;
            byte[] data;
            try (FileInputStream fis = new FileInputStream(f);
                 ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
                data = baos.toByteArray();
            }
            JSONObject root = new JSONObject(new String(data, StandardCharsets.UTF_8));
            shuffleOn = root.optBoolean("shuffle", false);
            repeatMode = root.optInt("repeatMode", REPEAT_OFF);
            queueSource = root.optString("queueSource", "");
            pendingSeekMs = Math.max(0, root.optInt("positionMs", 0));

            originalQueue.clear();
            JSONArray origArr = root.optJSONArray("originalQueue");
            if (origArr != null) {
                for (int i = 0; i < origArr.length(); i++) {
                    TrackItem t = TrackItem.fromJson(origArr.optJSONObject(i));
                    if (t != null) originalQueue.add(t);
                }
            }

            queue.clear();
            JSONArray qArr = root.optJSONArray("queue");
            if (qArr != null) {
                for (int i = 0; i < qArr.length(); i++) {
                    TrackItem t = TrackItem.fromJson(qArr.optJSONObject(i));
                    if (t != null) queue.add(t);
                }
            }

            if (queue.isEmpty() && !originalQueue.isEmpty()) queue.addAll(originalQueue);
            if (originalQueue.isEmpty() && !queue.isEmpty()) originalQueue.addAll(queue);

            int savedIdx = root.optInt("currentIndex", -1);
            if (!queue.isEmpty()) {
                currentIndex = Math.max(0, Math.min(savedIdx, queue.size() - 1));
                TrackItem cur = getCurrentTrack();
                if (cur != null) {
                    currentTitle = cur.title;
                    currentArtist = cur.artist;
                    currentAlbum = cur.album;
                    currentSourceTag = cur.isRemote ? (cur.source.isEmpty() ? "ytm" : cur.source) : "";
                    currentDurationMs = cur.duration > 0 ? cur.duration * 1000L : 0L;
                    loadArtworkForTrackAsync(cur, loadToken);
                }
            } else {
                currentIndex = -1;
            }
            rebuildQueueJson();
            publishSnapshot(false);
        } catch (Throwable ignored) {
        }
    }

    private void persistStateAsync() {
        try {
            JSONObject root = new JSONObject();
            root.put("shuffle", shuffleOn);
            root.put("repeatMode", repeatMode);
            root.put("queueSource", queueSource != null ? queueSource : "");
            root.put("currentIndex", currentIndex);
            root.put("positionMs", (int) Math.round(getCurrentPosSec() * 1000.0));

            JSONArray qArr = new JSONArray();
            int maxSave = Math.min(queue.size(), 600);
            for (int i = 0; i < maxSave; i++) qArr.put(queue.get(i).toJson());
            root.put("queue", qArr);

            JSONArray origArr = new JSONArray();
            int maxOrig = Math.min(originalQueue.size(), 600);
            for (int i = 0; i < maxOrig; i++) origArr.put(originalQueue.get(i).toJson());
            root.put("originalQueue", origArr);

            final byte[] payload = root.toString().getBytes(StandardCharsets.UTF_8);
            final File dir = getApplicationContext().getFilesDir();
            persistExecutor.execute(() -> {
                File dest = new File(dir, STATE_FILE);
                File tmp = new File(dir, STATE_FILE + ".tmp");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(payload);
                    fos.flush();
                    if (!tmp.renameTo(dest)) {
                        try (FileOutputStream fos2 = new FileOutputStream(dest)) {
                            fos2.write(payload);
                        }
                        tmp.delete();
                    }
                } catch (Throwable ignored) {
                    tmp.delete();
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void rebuildQueueJson() {
        try {
            JSONObject q = new JSONObject();
            q.put("currentIndex", currentIndex);
            JSONArray arr = new JSONArray();
            for (TrackItem t : queue) arr.put(t.toJson());
            q.put("tracks", arr);
            lastQueueJson = q.toString();
        } catch (Throwable ignored) {
        }
    }

    private boolean isCurrentlyPlaying() {
        try {
            return player != null && prepared && player.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    private TrackItem getCurrentTrack() {
        if (currentIndex >= 0 && currentIndex < queue.size()) {
            return queue.get(currentIndex);
        }
        return null;
    }

    private void applyQueueAndPlay(QueuePayload payload) {
        if (payload.forceShuffle == 0) shuffleOn = false;
        else if (payload.forceShuffle == 1) shuffleOn = true;
        queueSource = payload.queueSource != null ? payload.queueSource : "custom";

        List<TrackItem> deduped = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        Map<String, Integer> sigToIndex = new HashMap<>();
        int mappedStartIndex = -1;

        for (int i = 0; i < payload.tracks.size(); i++) {
            TrackItem t = payload.tracks.get(i);
            if (t == null) continue;
            String sig = t.dedupSignature();
            if (seenIds.contains(t.id)) {
                if (i == payload.startIndex && sigToIndex.containsKey(sig)) {
                    mappedStartIndex = sigToIndex.get(sig);
                }
                continue;
            }
            Integer existingIdx = sigToIndex.get(sig);
            if (existingIdx != null) {
                if (i == payload.startIndex) mappedStartIndex = existingIdx;
                continue;
            }
            int newIdx = deduped.size();
            deduped.add(t);
            seenIds.add(t.id);
            sigToIndex.put(sig, newIdx);
            if (i == payload.startIndex) mappedStartIndex = newIdx;
        }

        originalQueue.clear();
        originalQueue.addAll(deduped);
        queue.clear();

        if (originalQueue.isEmpty()) {
            clearQueueToEmptyState();
            return;
        }

        if (shuffleOn) {
            Random rng = new Random(System.nanoTime());
            if (payload.startIndex < 0 || mappedStartIndex < 0) {
                queue.addAll(originalQueue);
                Collections.shuffle(queue, rng);
                currentIndex = 0;
            } else {
                int safeIdx = Math.max(0, Math.min(mappedStartIndex, originalQueue.size() - 1));
                TrackItem chosen = originalQueue.get(safeIdx);
                List<TrackItem> rest = new ArrayList<>(originalQueue.size() - 1);
                for (int i = 0; i < originalQueue.size(); i++) {
                    if (i != safeIdx) rest.add(originalQueue.get(i));
                }
                shuffleDistinct(rest, rng);
                queue.add(chosen);
                queue.addAll(rest);
                currentIndex = 0;
            }
        } else {
            queue.addAll(originalQueue);
            int targetIdx = mappedStartIndex >= 0 ? mappedStartIndex : Math.max(0, payload.startIndex);
            currentIndex = Math.max(0, Math.min(targetIdx, queue.size() - 1));
        }

        rebuildQueueJson();
        loadCurrentTrack(0, payload.autoplay);
    }

    private static void shuffleDistinct(List<TrackItem> list, Random rng) {
        if (list == null || list.size() < 2) return;
        if (list.size() == 2) {
            Collections.swap(list, 0, 1);
            return;
        }
        List<String> before = new ArrayList<>(list.size());
        for (TrackItem t : list) before.add(t.id);
        for (int tries = 0; tries < 3; tries++) {
            Collections.shuffle(list, rng);
            boolean same = true;
            for (int i = 0; i < list.size(); i++) {
                if (!before.get(i).equals(list.get(i).id)) {
                    same = false;
                    break;
                }
            }
            if (!same) break;
        }
    }

    private void setShuffleInternal(boolean enabled) {
        if (shuffleOn == enabled) {
            updateSessionAndNotification(isCurrentlyPlaying());
            publishSnapshot(isCurrentlyPlaying());
            return;
        }
        shuffleOn = enabled;
        if (originalQueue.isEmpty() && !queue.isEmpty()) {
            originalQueue.addAll(queue);
        }
        if (queue.size() > 1 || originalQueue.size() > 1) {
            TrackItem cur = getCurrentTrack();
            queue.clear();
            if (shuffleOn) {
                List<TrackItem> rest = new ArrayList<>(originalQueue.size());
                for (TrackItem t : originalQueue) {
                    if (cur == null || !t.id.equals(cur.id)) rest.add(t);
                }
                shuffleDistinct(rest, new Random(System.nanoTime()));
                if (cur != null) {
                    queue.add(cur);
                    queue.addAll(rest);
                    currentIndex = 0;
                } else {
                    queue.addAll(rest);
                    currentIndex = queue.isEmpty() ? -1 : 0;
                }
            } else {
                queue.addAll(originalQueue);
                currentIndex = -1;
                if (cur != null) {
                    for (int i = 0; i < queue.size(); i++) {
                        if (queue.get(i).id.equals(cur.id)) {
                            currentIndex = i;
                            break;
                        }
                    }
                }
                if (currentIndex < 0 && !queue.isEmpty()) currentIndex = 0;
            }
        }
        rebuildQueueJson();
        persistStateAsync();
        boolean playing = isCurrentlyPlaying();
        updateSessionAndNotification(playing);
        publishSnapshot(playing);
    }

    private void upgradeRemoteTrackInternal(String remoteId, TrackItem localTrack) {
        boolean changed = false;
        for (int i = 0; i < originalQueue.size(); i++) {
            TrackItem t = originalQueue.get(i);
            if (remoteId.equals(t.remoteId) && t.isRemote) {
                originalQueue.set(i, localTrack);
                changed = true;
            }
        }
        for (int i = 0; i < queue.size(); i++) {
            TrackItem t = queue.get(i);
            if (remoteId.equals(t.remoteId) && t.isRemote) {
                queue.set(i, localTrack);
                changed = true;
            }
        }
        if (changed) {
            TrackItem cur = getCurrentTrack();
            if (cur != null && !cur.isRemote) {
                currentSourceTag = "";
                updateMetadata();
            }
            rebuildQueueJson();
            persistStateAsync();
            updateSessionAndNotification(isCurrentlyPlaying());
            publishSnapshot(isCurrentlyPlaying());
        }
    }


    private void clearQueueToEmptyState() {
        loadToken++;
        cancelPrepareWatchdog();
        loadingStream = false;
        pendingPlay = false;
        pendingSeekMs = 0;
        pausedByTransientFocus = false;
        handler.removeCallbacks(progressTicker);
        releasePlayer();
        abandonAudioFocus();

        originalQueue.clear();
        queue.clear();
        currentIndex = -1;
        queueSource = "";
        currentTitle = "Ничего не играет";
        currentArtist = "";
        currentAlbum = "";
        currentSourceTag = "";
        currentDurationMs = 0;
        currentArtwork = null;
        currentArtworkTrackId = null;

        rebuildQueueJson();
        persistStateAsync();

        if (mediaSession != null) {
            try {
                mediaSession.setMetadata(new MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, "Ничего не играет")
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, "")
                        .putLong(MediaMetadata.METADATA_KEY_DURATION, 0)
                        .build());
                mediaSession.setPlaybackState(new PlaybackState.Builder()
                        .setActions(0L)
                        .setState(PlaybackState.STATE_STOPPED, 0, 0f)
                        .build());
            } catch (Throwable ignored) {
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIF_ID);

        publishSnapshot(false);
    }

    private static boolean sameTrackList(List<TrackItem> a, List<TrackItem> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            TrackItem x = a.get(i);
            TrackItem y = b.get(i);
            if (!x.id.equals(y.id)
                    || x.isRemote != y.isRemote
                    || !x.title.equals(y.title)
                    || !x.artist.equals(y.artist)
                    || !x.album.equals(y.album)
                    || x.duration != y.duration) {
                return false;
            }
        }
        return true;
    }

    private void syncLibraryInternal(String libraryJson) {
        try {
            JSONObject root = new JSONObject(libraryJson);
            JSONArray tracksArr = root.optJSONArray("tracks");
            JSONObject playlistsObj = root.optJSONObject("playlists");
            JSONObject albumsObj = root.optJSONObject("albums");

            List<TrackItem> freshAll = new ArrayList<>();
            Map<String, TrackItem> freshById = new HashMap<>();
            Map<Long, TrackItem> freshByMediaId = new HashMap<>();
            Map<String, TrackItem> freshByRemoteId = new HashMap<>();

            if (tracksArr != null) {
                for (int i = 0; i < tracksArr.length(); i++) {
                    TrackItem t = TrackItem.fromJson(tracksArr.optJSONObject(i));
                    if (t == null) continue;
                    freshAll.add(t);
                    freshById.put(t.id, t);
                    if (t.mediaId > 0) freshByMediaId.put(t.mediaId, t);
                    if (!t.remoteId.isEmpty()) freshByRemoteId.put(t.remoteId, t);
                }
            }

            if (queue.isEmpty() && originalQueue.isEmpty()) {
                if (freshAll.isEmpty()) {
                    if (currentIndex != -1 || !currentArtist.isEmpty() || !"Ничего не играет".equals(currentTitle)) {
                        clearQueueToEmptyState();
                    }
                }
                return;
            }

            TrackItem prevCurrent = getCurrentTrack();
            int prevIndex = currentIndex;
            boolean wasPlaying = isCurrentlyPlaying();

            List<TrackItem> nextOriginal = new ArrayList<>();
            boolean matchedSource = false;

            if ("all".equals(queueSource)) {
                matchedSource = true;
                Set<String> seenSig = new HashSet<>();
                for (TrackItem t : freshAll) {
                    if (seenSig.add(t.dedupSignature())) nextOriginal.add(t);
                }
            } else if (queueSource != null && queueSource.startsWith("playlist:") && playlistsObj != null) {
                matchedSource = true;
                String plName = queueSource.substring("playlist:".length());
                JSONArray ids = playlistsObj.optJSONArray(plName);
                if (ids != null) {
                    Set<String> seenSig = new HashSet<>();
                    for (int i = 0; i < ids.length(); i++) {
                        TrackItem t = freshById.get(ids.optString(i, ""));
                        if (t != null && seenSig.add(t.dedupSignature())) nextOriginal.add(t);
                    }
                }
            } else if (queueSource != null && queueSource.startsWith("album:") && albumsObj != null) {
                matchedSource = true;
                String albName = queueSource.substring("album:".length());
                JSONArray ids = albumsObj.optJSONArray(albName);
                if (ids != null) {
                    Set<String> seenSig = new HashSet<>();
                    for (int i = 0; i < ids.length(); i++) {
                        TrackItem t = freshById.get(ids.optString(i, ""));
                        if (t != null && seenSig.add(t.dedupSignature())) nextOriginal.add(t);
                    }
                }
            }

            if (!matchedSource) {
                List<TrackItem> srcList = !originalQueue.isEmpty() ? originalQueue : queue;
                for (TrackItem t : srcList) {
                    if (t.isRemote) {
                        TrackItem upgraded = !t.remoteId.isEmpty() ? freshByRemoteId.get(t.remoteId) : null;
                        nextOriginal.add(upgraded != null ? upgraded : t);
                    } else {
                        TrackItem fresh = freshById.get(t.id);
                        if (fresh == null && t.mediaId > 0) fresh = freshByMediaId.get(t.mediaId);
                        if (fresh != null) nextOriginal.add(fresh);
                    }
                }
            }

            if (nextOriginal.isEmpty()) {
                clearQueueToEmptyState();
                return;
            }

            List<TrackItem> nextQueue = new ArrayList<>();
            if (!shuffleOn) {
                nextQueue.addAll(nextOriginal);
            } else {
                Map<String, TrackItem> validById = new HashMap<>();
                Map<Long, TrackItem> validByMid = new HashMap<>();
                for (TrackItem t : nextOriginal) {
                    validById.put(t.id, t);
                    if (t.mediaId > 0) validByMid.put(t.mediaId, t);
                }
                Set<String> keptIds = new HashSet<>();
                for (TrackItem t : queue) {
                    TrackItem fresh = validById.get(t.id);
                    if (fresh == null && !t.isRemote && t.mediaId > 0) fresh = validByMid.get(t.mediaId);
                    if (fresh != null && keptIds.add(fresh.id)) {
                        nextQueue.add(fresh);
                    }
                }
                List<TrackItem> added = new ArrayList<>();
                for (TrackItem t : nextOriginal) {
                    if (keptIds.add(t.id)) added.add(t);
                }
                if (!added.isEmpty()) {
                    Random rng = new Random(System.nanoTime());
                    Collections.shuffle(added, rng);
                    int curPosInNext = -1;
                    if (prevCurrent != null) {
                        for (int i = 0; i < nextQueue.size(); i++) {
                            if (nextQueue.get(i).id.equals(prevCurrent.id)) {
                                curPosInNext = i;
                                break;
                            }
                        }
                    }
                    int base = Math.max(0, curPosInNext + 1);
                    for (TrackItem nt : added) {
                        int span = Math.max(1, nextQueue.size() - base + 1);
                        int pos = base + rng.nextInt(span);
                        nextQueue.add(Math.min(pos, nextQueue.size()), nt);
                    }
                }
            }

            int newCurrentIdx = -1;
            if (prevCurrent != null) {
                for (int i = 0; i < nextQueue.size(); i++) {
                    TrackItem cand = nextQueue.get(i);
                    if (cand.id.equals(prevCurrent.id)
                            || (!prevCurrent.isRemote && prevCurrent.mediaId > 0 && cand.mediaId == prevCurrent.mediaId)) {
                        newCurrentIdx = i;
                        break;
                    }
                }
            }

            if (newCurrentIdx == prevIndex && sameTrackList(queue, nextQueue) && sameTrackList(originalQueue, nextOriginal)) {
                return;
            }

            originalQueue.clear();
            originalQueue.addAll(nextOriginal);
            queue.clear();
            queue.addAll(nextQueue);

            if (newCurrentIdx >= 0) {
                currentIndex = newCurrentIdx;
                TrackItem cur = queue.get(currentIndex);
                currentTitle = cur.title;
                currentArtist = cur.artist;
                currentAlbum = cur.album;
                currentSourceTag = cur.isRemote ? (cur.source.isEmpty() ? "ytm" : cur.source) : "";
                if (cur.duration > 0 && currentDurationMs <= 0) {
                    currentDurationMs = cur.duration * 1000L;
                }
                rebuildQueueJson();
                persistStateAsync();
                updateMetadata();
                updateSessionAndNotification(wasPlaying);
                publishSnapshot(wasPlaying);
            } else {
                currentIndex = Math.max(0, Math.min(prevIndex, queue.size() - 1));
                rebuildQueueJson();
                loadCurrentTrack(0, wasPlaying);
            }
        } catch (Throwable ignored) {
        }
    }

    private void playNextInternal(boolean manualSkip) {
        if (queue.isEmpty()) {
            updateSessionAndNotification(false);
            return;
        }
        if (!manualSkip && repeatMode == REPEAT_ONE) {
            loadCurrentTrack(0, true);
            return;
        }
        if (currentIndex + 1 < queue.size()) {
            currentIndex++;
        } else {
            if (shuffleOn && queue.size() > 2) {
                TrackItem lastPlayed = getCurrentTrack();
                Collections.shuffle(queue, new Random(System.nanoTime()));
                if (lastPlayed != null && queue.get(0).id.equals(lastPlayed.id)) {
                    Collections.swap(queue, 0, queue.size() - 1);
                }
            }
            currentIndex = 0;
        }
        rebuildQueueJson();
        loadCurrentTrack(0, true);
    }

    private void playPrevInternal() {
        if (player != null && prepared) {
            try {
                if (player.getCurrentPosition() > 3000) {
                    seekInternal(0);
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        if (queue.isEmpty()) {
            updateSessionAndNotification(false);
            return;
        }
        currentIndex = currentIndex > 0 ? currentIndex - 1 : queue.size() - 1;
        rebuildQueueJson();
        loadCurrentTrack(0, true);
    }

    private void loadArtworkForTrackAsync(TrackItem track, int token) {
        if (track == null) return;
        if (track.id.equals(currentArtworkTrackId) && currentArtwork != null && !currentArtwork.isRecycled()) {
            return;
        }
        currentArtworkTrackId = track.id;
        coverExecutor.execute(() -> {
            Bitmap bmp = null;
            try {
                if (!track.isRemote) {
                    bmp = CoverArtManager.getInstance().loadLocalCoverBitmap(
                            getApplicationContext(), track.mediaId, track.albumId, track.remoteId, 384);
                } else if (!track.thumb.isEmpty()) {
                    String hiRes = CoverArtManager.resizeGoogleCoverUrl(track.thumb, 384);
                    bmp = CoverArtManager.getInstance().loadRemoteCoverBitmap(
                            hiRes, ShardYtEngine.getInstance().getHttpClient(), 384);
                }
            } catch (Throwable ignored) {
            }
            final Bitmap loadedBmp = bmp;
            final Bitmap finalArt = (loadedBmp != null)
                    ? loadedBmp
                    : CoverArtManager.getInstance().getPlaceholderNotificationBitmap();
            handler.post(() -> {
                if (token != loadToken) {
                    if (loadedBmp != null && !loadedBmp.isRecycled()) loadedBmp.recycle();
                    return;
                }
                Bitmap prev = currentArtwork;
                currentArtwork = finalArt;
                if (prev != null && prev != finalArt
                        && prev != CoverArtManager.getInstance().getPlaceholderNotificationBitmap()
                        && !prev.isRecycled()) {
                    prev.recycle();
                }
                updateMetadata();
                updateSessionAndNotification(isCurrentlyPlaying());
            });
        });
    }

    private void loadCurrentTrack(int startMs, boolean autoplay) {
        loadCurrentTrackInternal(startMs, autoplay, false, true);
    }

    private void loadCurrentTrackInternal(int startMs, boolean autoplay, boolean forceFreshResolve, boolean resetRetries) {
        TrackItem track = getCurrentTrack();
        if (track == null) {
            releasePlayer();
            loadingStream = false;
            persistStateAsync();
            updateSessionAndNotification(false);
            publishSnapshot(false);
            return;
        }

        if (resetRetries) prematureRetryCount = 0;
        releasePlayer();
        currentTitle = track.title;
        currentArtist = track.artist;
        currentAlbum = track.album;
        currentSourceTag = track.isRemote ? (track.source.isEmpty() ? "ytm" : track.source) : "";
        currentDurationMs = track.duration > 0 ? track.duration * 1000L : 0L;
        pendingPlay = autoplay;
        pendingSeekMs = Math.max(0, startMs);
        final int token = ++loadToken;

        persistStateAsync();
        loadArtworkForTrackAsync(track, token);

        if (track.mediaId > 0 || !track.filePath.isEmpty()) {
            loadingStream = false;
            prepareLocal(track.mediaId, track.filePath, token, autoplay);
            publishSnapshot(autoplay);
            return;
        }

        if (!track.remoteId.isEmpty()) {
            loadingStream = true;
            acquireWifiLock();
            updateMetadata();
            updateSessionAndNotification(autoplay);
            publishSnapshot(false);

            final String remoteId = track.remoteId;
            resolveExecutor.execute(() -> {
                if (token != loadToken) return;
                ShardYtEngine.ResolvedStreamInfo info = null;
                Exception lastErr = null;
                for (int attempt = 0; attempt < 2; attempt++) {
                    if (token != loadToken) return;
                    boolean fresh = forceFreshResolve || attempt > 0;
                    if (attempt > 0) {
                        ShardYtEngine.getInstance().resetConnections();
                        ShardYtEngine.getInstance().evictStreamCache(remoteId);
                    }
                    try {
                        info = ShardYtEngine.getInstance().resolveAudioInfo(remoteId, fresh);
                        if (info != null && info.candidates != null && !info.candidates.isEmpty()) {
                            break;
                        }
                    } catch (Exception e) {
                        lastErr = e;
                    }
                }
                if (token != loadToken) return;
                if (info != null && info.candidates != null && !info.candidates.isEmpty()) {
                    final ShardYtEngine.ResolvedStreamInfo resolved = info;
                    handler.post(() -> {
                        if (token != loadToken) return;
                        if (resolved.durationSec > 0) currentDurationMs = resolved.durationSec * 1000L;
                        prepareRemoteCandidate(resolved.candidates, 0, remoteId, token, autoplay);
                    });
                } else {
                    final String msg = ShardYtEngine.safeMsg(lastErr != null ? lastErr : new Exception("Не удалось загрузить поток"));
                    handler.post(() -> {
                        if (token != loadToken) return;
                        loadingStream = false;
                        releaseWifiLock();
                        updateSessionAndNotification(false);
                        publishSnapshot(false);
                        emitError(msg);
                    });
                }
            });
            return;
        }

        loadingStream = false;
        updateSessionAndNotification(false);
        publishSnapshot(false);
        emitError("Пустой источник трека");
    }

    private void prepareLocal(long mediaId, String filePath, int token, boolean autoplay) {
        MediaPlayer mp = new MediaPlayer();
        player = mp;
        try {
            mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            mp.setAudioAttributes(buildAudioAttrs());
            if (mediaId > 0) {
                Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId);
                mp.setDataSource(getApplicationContext(), uri);
            } else {
                mp.setDataSource(filePath);
            }
            attachPlayerListeners(mp, token, null, 0, null, autoplay);
            mp.prepareAsync();
            updateMetadata();
            updateSessionAndNotification(autoplay);
        } catch (Exception e) {
            releasePlayer();
            updateSessionAndNotification(false);
            publishSnapshot(false);
            emitError("Файл недоступен");
        }
    }

    private void cancelPrepareWatchdog() {
        if (prepareWatchdog != null) {
            handler.removeCallbacks(prepareWatchdog);
            prepareWatchdog = null;
        }
    }

    private void prepareRemoteCandidate(
            List<ShardYtEngine.StreamCandidate> candidates,
            int idx,
            String remoteId,
            int token,
            boolean autoplay
    ) {
        if (token != loadToken) return;
        if (candidates == null || idx >= candidates.size()) {
            cancelPrepareWatchdog();
            loadingStream = false;
            ShardYtEngine.getInstance().evictStreamCache(remoteId);
            releasePlayer();
            updateSessionAndNotification(false);
            publishSnapshot(false);
            emitError("Не удалось запустить поток");
            return;
        }

        releasePlayer();
        acquireWifiLock();
        loadingStream = true;
        ShardYtEngine.StreamCandidate cand = candidates.get(idx);

        MediaPlayer mp = new MediaPlayer();
        player = mp;
        try {
            mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            mp.setAudioAttributes(buildAudioAttrs());
            String proxyUrl = LocalStreamProxy.getInstance().registerStream(cand.url, cand.isOpus, remoteId);
            mp.setDataSource(proxyUrl);
            attachPlayerListeners(mp, token, candidates, idx, remoteId, autoplay);
            mp.prepareAsync();

            cancelPrepareWatchdog();
            prepareWatchdog = () -> {
                if (token != loadToken || player != mp || prepared) return;
                prepareRemoteCandidate(candidates, idx + 1, remoteId, token, autoplay);
            };
            handler.postDelayed(prepareWatchdog, 15000L);
        } catch (Exception e) {
            releasePlayer();
            prepareRemoteCandidate(candidates, idx + 1, remoteId, token, autoplay);
        }
    }

    private void finishPreparedStart(MediaPlayer p, int token) {
        if (token != loadToken || p != player || !prepared) return;
        updateMetadata();
        if (pendingPlay) {
            playInternal();
        } else {
            updateSessionAndNotification(false);
            publishSnapshot(false);
        }
    }

    private void attachPlayerListeners(
            MediaPlayer mp,
            int token,
            List<ShardYtEngine.StreamCandidate> remoteCandidates,
            int remoteIdx,
            String remoteId,
            boolean autoplay
    ) {
        mp.setOnPreparedListener(p -> {
            if (token != loadToken || p != player) return;
            cancelPrepareWatchdog();
            prepared = true;
            loadingStream = false;
            int dur = p.getDuration();
            if (dur > 0) currentDurationMs = dur;

            int targetSeek = pendingSeekMs;
            pendingSeekMs = 0;
            if (targetSeek > 1000 && currentDurationMs > 2000) {
                int clamped = (int) Math.min(targetSeek, currentDurationMs - 400);
                final boolean[] done = {false};
                final Runnable fallback = () -> {
                    if (done[0]) return;
                    done[0] = true;
                    try { p.setOnSeekCompleteListener(null); } catch (Throwable ignored) {}
                    finishPreparedStart(p, token);
                };
                p.setOnSeekCompleteListener(mp2 -> {
                    if (done[0]) return;
                    done[0] = true;
                    handler.removeCallbacks(fallback);
                    try { mp2.setOnSeekCompleteListener(null); } catch (Throwable ignored) {}
                    finishPreparedStart(mp2, token);
                });
                handler.postDelayed(fallback, 1500L);
                try {
                    p.seekTo(clamped);
                } catch (Exception e) {
                    fallback.run();
                }
            } else {
                finishPreparedStart(p, token);
            }
        });

        mp.setOnCompletionListener(p -> {
            if (token != loadToken || p != player) return;
            handler.removeCallbacks(progressTicker);

            TrackItem cur = getCurrentTrack();
            long posMs = 0L;
            try { posMs = Math.max(0, p.getCurrentPosition()); } catch (Exception ignored) {}
            long durMs = currentDurationMs > 0
                    ? currentDurationMs
                    : (cur != null && cur.duration > 0 ? cur.duration * 1000L : 0L);

            // Защита от преждевременного обрыва HTTP-потока на нескачанных треках
            if (cur != null && cur.isRemote && durMs > 15000L && posMs > 1000L
                    && posMs < (durMs - 5000L) && prematureRetryCount < 2) {
                prematureRetryCount++;
                ShardYtEngine.getInstance().evictStreamCache(cur.remoteId);
                loadCurrentTrackInternal((int) posMs, true, true, false);
                return;
            }
            playNextInternal(false);
        });

        mp.setOnErrorListener((p, what, extra) -> {
            if (token != loadToken) return true;
            cancelPrepareWatchdog();
            if (remoteCandidates != null && remoteIdx + 1 < remoteCandidates.size()) {
                prepareRemoteCandidate(remoteCandidates, remoteIdx + 1, remoteId, token, autoplay);
                return true;
            }
            loadingStream = false;
            if (remoteId != null) ShardYtEngine.getInstance().evictStreamCache(remoteId);
            releasePlayer();
            updateSessionAndNotification(false);
            publishSnapshot(false);
            emitError(remoteId != null ? "Ошибка аудиопотока" : "Не удалось воспроизвести файл");
            return true;
        });
    }

    private AudioAttributes buildAudioAttrs() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
    }

    private void cancelLoadingInternal() {
        loadToken++;
        cancelPrepareWatchdog();
        loadingStream = false;
        pendingPlay = false;
        handler.removeCallbacks(progressTicker);
        releasePlayer();
        persistStateAsync();
        updateSessionAndNotification(false);
        publishSnapshot(false);
    }

    private void playInternal() {
        pendingPlay = true;
        if (player == null || (!prepared && !loadingStream)) {
            if (player != null) releasePlayer();
            if (getCurrentTrack() != null && !loadingStream) {
                loadCurrentTrack(pendingSeekMs, true);
            } else {
                updateSessionAndNotification(loadingStream);
                publishSnapshot(false);
            }
            return;
        }
        if (!prepared) return;
        if (!requestAudioFocus()) {
            updateSessionAndNotification(false);
            publishSnapshot(false);
            return;
        }
        try {
            TrackItem cur = getCurrentTrack();
            if (cur != null && cur.isRemote) acquireWifiLock();
            player.setVolume(1.0f, 1.0f);
            if (!player.isPlaying()) player.start();
            updateSessionAndNotification(true);
            publishSnapshot(true);
            handler.removeCallbacks(progressTicker);
            handler.post(progressTicker);
        } catch (Exception ignored) {
        }
    }

    private void pauseInternal() {
        if (loadingStream) {
            cancelLoadingInternal();
            return;
        }
        pendingPlay = false;
        handler.removeCallbacks(progressTicker);
        releaseWifiLock();
        if (player != null && prepared) {
            try {
                pendingSeekMs = Math.max(0, player.getCurrentPosition());
                if (player.isPlaying()) player.pause();
            } catch (Exception ignored) {
            }
        }
        persistStateAsync();
        updateSessionAndNotification(false);
        publishSnapshot(false);
    }

    private void seekInternal(int posMs) {
        pendingSeekMs = Math.max(0, posMs);
        if (player != null && prepared) {
            try {
                int dur = player.getDuration();
                int target = dur > 500 ? Math.min(pendingSeekMs, dur - 200) : pendingSeekMs;
                player.seekTo(Math.max(0, target));
                boolean playing = player.isPlaying();
                persistStateAsync();
                updateSessionAndNotification(playing);
                publishPositionTick(playing);
            } catch (Exception ignored) {
            }
        } else {
            persistStateAsync();
            publishPositionTick(false);
        }
    }

    private void stopInternal() {
        persistStateAsync();
        loadToken++;
        loadingStream = false;
        pausedByTransientFocus = false;
        handler.removeCallbacks(progressTicker);
        releasePlayer();
        abandonAudioFocus();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
        publishSnapshot(false);
        stopSelf();
    }

    private void releasePlayer() {
        cancelPrepareWatchdog();
        prepared = false;
        releaseWifiLock();
        final MediaPlayer old = player;
        player = null;
        if (old != null) {
            try {
                old.setOnPreparedListener(null);
                old.setOnCompletionListener(null);
                old.setOnErrorListener(null);
            } catch (Throwable ignored) {
            }
            releaseExecutor.execute(() -> {
                try { old.stop(); } catch (Throwable ignored) {}
                try { old.release(); } catch (Throwable ignored) {}
            });
        }
    }

    private void acquireWifiLock() {
        try {
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Throwable ignored) {
        }
    }

    private void releaseWifiLock() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {
        }
    }

    private double getCurrentPosSec() {
        if (player != null && prepared) {
            try {
                return Math.max(0, player.getCurrentPosition()) / 1000.0;
            } catch (Exception ignored) {
            }
        }
        return pendingSeekMs / 1000.0;
    }

    private double getCurrentDurSec() {
        if (player != null && prepared) {
            try {
                int d = player.getDuration();
                if (d > 0) return d / 1000.0;
            } catch (Exception ignored) {
            }
        }
        return currentDurationMs / 1000.0;
    }

    private String buildSnapshotJson(boolean playing) {
        try {
            JSONObject o = new JSONObject();
            o.put("playing", playing);
            o.put("loading", loadingStream);
            o.put("position", getCurrentPosSec());
            o.put("duration", getCurrentDurSec());
            o.put("shuffle", shuffleOn);
            o.put("repeatMode", repeatMode);
            o.put("currentIndex", currentIndex);
            o.put("queueLength", queue.size());
            TrackItem cur = getCurrentTrack();
            o.put("track", cur != null ? cur.toJson() : JSONObject.NULL);
            return o.toString();
        } catch (Exception e) {
            return lastSnapshotJson;
        }
    }

    private void publishSnapshot(boolean playing) {
        String snap = buildSnapshotJson(playing);
        lastSnapshotJson = snap;
        Callback cb = callback;
        if (cb != null) cb.onStateSnapshot(snap);
    }

    private void publishPositionTick(boolean playing) {
        double pos = getCurrentPosSec();
        double dur = getCurrentDurSec();
        lastSnapshotJson = buildSnapshotJson(playing);
        Callback cb = callback;
        if (cb != null) cb.onPositionTick(playing, pos, dur, loadingStream);
    }

    private void emitError(String message) {
        Callback cb = callback;
        if (cb != null) cb.onError(message);
    }

    private String buildNotifSubtitle() {
        String base;
        if (!currentArtist.isEmpty() && !currentAlbum.isEmpty()) {
            base = currentArtist + " · " + currentAlbum;
        } else if (!currentArtist.isEmpty()) {
            base = currentArtist;
        } else {
            base = currentAlbum;
        }
        if (!currentSourceTag.isEmpty()) {
            return base.isEmpty() ? currentSourceTag : (currentSourceTag + " · " + base);
        }
        return base;
    }

    private void updateMetadata() {
        if (mediaSession == null) return;
        MediaMetadata.Builder mb = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, buildNotifSubtitle())
                .putLong(MediaMetadata.METADATA_KEY_DURATION, currentDurationMs);
        if (currentAlbum != null && !currentAlbum.isEmpty()) {
            mb.putString(MediaMetadata.METADATA_KEY_ALBUM, currentAlbum);
        }
        Bitmap art = (currentArtwork != null && !currentArtwork.isRecycled())
                ? currentArtwork
                : CoverArtManager.getInstance().getPlaceholderNotificationBitmap();
        if (art != null && !art.isRecycled()) {
            mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
            mb.putBitmap(MediaMetadata.METADATA_KEY_ART, art);
        }
        mediaSession.setMetadata(mb.build());
    }

    private void promoteToForegroundSafe(boolean active) {
        Notification notif = buildNotification(active);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable ignored) {
        }
    }

    private void updateSessionAndNotification(boolean playing) {
        if (mediaSession == null) return;
        long pos = (long) (getCurrentPosSec() * 1000.0);
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO;

        int shuffleIcon = shuffleOn ? R.drawable.ic_notif_shuffle : R.drawable.ic_notif_order;
        String shuffleLabel = shuffleOn ? "Вперемешку" : "По очереди";

        int repeatIcon = (repeatMode == REPEAT_ONE) ? R.drawable.ic_notif_repeat_on : R.drawable.ic_notif_repeat_off;
        String repeatLabel = (repeatMode == REPEAT_ONE) ? "По кругу" : "Нет";

        int pbState = loadingStream
                ? PlaybackState.STATE_BUFFERING
                : (playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED);

        // В Android 13/14 MediaStyle: 1-я кастомная кнопка (слева) — Shuffle, 2-я кастомная кнопка (справа от кнопок) — По кругу / Нет
        PlaybackState state = new PlaybackState.Builder()
                .setActions(actions)
                .setState(pbState, pos, playing ? 1.0f : 0.0f)
                .addCustomAction(new PlaybackState.CustomAction.Builder(
                        ACTION_TOGGLE_SHUFFLE, shuffleLabel, shuffleIcon).build())
                .addCustomAction(new PlaybackState.CustomAction.Builder(
                        ACTION_CYCLE_REPEAT, repeatLabel, repeatIcon).build())
                .build();
        mediaSession.setPlaybackState(state);

        boolean active = playing || loadingStream;
        Notification notif = buildNotification(active);
        if (active) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIF_ID, notif);
                }
            } catch (Throwable ignored) {
            }
        } else {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, notif);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH);
                } else {
                    stopForeground(false);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private PendingIntent serviceIntent(String action, int reqCode) {
        Intent i = new Intent(this, ShardPlaybackService.class)
                .setAction(action)
                .putExtra("asForeground", true);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return PendingIntent.getForegroundService(this, reqCode, i, flags);
        }
        return PendingIntent.getService(this, reqCode, i, flags);
    }

    private Notification buildNotification(boolean playing) {
        int shuffleIcon = shuffleOn ? R.drawable.ic_notif_shuffle : R.drawable.ic_notif_order;
        String shuffleLabel = shuffleOn ? "Вперемешку" : "По очереди";
        int repeatIcon = (repeatMode == REPEAT_ONE) ? R.drawable.ic_notif_repeat_on : R.drawable.ic_notif_repeat_off;
        String repeatLabel = (repeatMode == REPEAT_ONE) ? "По кругу" : "Нет";

        Intent openApp = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(this, 0, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Action shuffleAct = new Notification.Action.Builder(
                Icon.createWithResource(this, shuffleIcon),
                shuffleLabel, serviceIntent(ACTION_TOGGLE_SHUFFLE, 4)).build();
        Notification.Action prevAct = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_previous),
                "Назад", serviceIntent(ACTION_PREV, 1)).build();
        Notification.Action playAct = new Notification.Action.Builder(
                Icon.createWithResource(this, playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play),
                playing ? "Пауза" : "Играть", serviceIntent(ACTION_TOGGLE, 2)).build();
        Notification.Action nextAct = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_next),
                "Вперёд", serviceIntent(ACTION_NEXT, 3)).build();
        Notification.Action repeatAct = new Notification.Action.Builder(
                Icon.createWithResource(this, repeatIcon),
                repeatLabel, serviceIntent(ACTION_CYCLE_REPEAT, 5)).build();

        Notification.MediaStyle style = new Notification.MediaStyle()
                .setMediaSession(mediaSession.getSessionToken())
                .setShowActionsInCompactView(1, 2, 3);

        Notification.Builder nb = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_shard)
                .setContentTitle(currentTitle)
                .setContentText(buildNotifSubtitle())
                .setContentIntent(contentPi)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setOngoing(playing)
                .addAction(shuffleAct)
                .addAction(prevAct)
                .addAction(playAct)
                .addAction(nextAct)
                .addAction(repeatAct)
                .setStyle(style);

        Bitmap art = (currentArtwork != null && !currentArtwork.isRecycled())
                ? currentArtwork
                : CoverArtManager.getInstance().getPlaceholderNotificationBitmap();
        if (art != null && !art.isRecycled()) {
            nb.setLargeIcon(art);
        }
        return nb.build();
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Воспроизведение shard", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(ch);
    }

    private boolean requestAudioFocus() {
        if (hasAudioFocus) return true;
        if (audioManager == null) return false;
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(buildAudioAttrs())
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(focusListener)
                .build();
        hasAudioFocus = (audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
        return hasAudioFocus;
    }

    private void abandonAudioFocus() {
        if (!hasAudioFocus || audioManager == null) return;
        if (focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
        hasAudioFocus = false;
    }

    @Override
    public void onDestroy() {
        persistStateAsync();
        if (activeInstance == this) activeInstance = null;
        loadToken++;
        handler.removeCallbacks(progressTicker);
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {
            }
            noisyRegistered = false;
        }
        releasePlayer();
        abandonAudioFocus();
        resolveExecutor.shutdownNow();
        coverExecutor.shutdownNow();
        releaseExecutor.shutdown();
        persistExecutor.shutdown();
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
            mediaSession = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}


