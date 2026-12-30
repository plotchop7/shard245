package com.shard.app;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;

import org.json.JSONArray;
import org.json.JSONObject;
import org.schabi.newpipe.extractor.Image;
import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.ListExtractor;
import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.Page;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.channel.ChannelInfo;
import org.schabi.newpipe.extractor.channel.ChannelInfoItem;
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler;
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandler;
import org.schabi.newpipe.extractor.playlist.PlaylistInfo;
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem;
import org.schabi.newpipe.extractor.search.SearchInfo;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ShardYtEngine {
    public static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    private static final int CHUNK_SIZE = 512 * 1024;
    private static final int MAX_CHUNK_BYTES = CHUNK_SIZE + 256 * 1024;
    private static final int MUXER_BUFFER_SIZE = 1024 * 1024;
    private static final long STREAM_CACHE_TTL_MS = 10 * 60 * 1000L;

    private static final Pattern PAT_VIDEO_ID = Pattern.compile("(?:[?&]v=|youtu\\.be/|/shorts/)([A-Za-z0-9_-]{11})");
    private static final Pattern PAT_PLAYLIST_ID = Pattern.compile("[?&]list=([A-Za-z0-9_-]+)");
    private static final Pattern PAT_CHANNEL_ID = Pattern.compile("/channel/([A-Za-z0-9_-]+)");
    private static final Pattern PAT_CONTENT_RANGE = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+)");
    private static final Pattern PAT_SITE_JUNK = Pattern.compile(
            "(?i)\\s*[(\\[]\\s*(?:hitmos|muzmo|zaycev|mp3party|drivemusic|sefon|zvuk|kissvk|muzyet|pesni|lightaudio|official\\s*(?:music\\s*)?(?:video|audio|lyric\\w*)|audio|hq|hd|320|256|192|128|flac|mp3)[^)\\]]*[)\\]]?"
    );
    private static final Pattern PAT_SEP = Pattern.compile("^(.+?)\\s+[-–—]\\s+(.+)$");

    private static final ShardYtEngine INSTANCE = new ShardYtEngine();

    public static ShardYtEngine getInstance() {
        return INSTANCE;
    }

    public interface CancelCheck {
        boolean isCancelled();
    }

    public interface ProgressCallback {
        void onProgress(int percent);
    }

    public static final class CleanedMeta {
        public final String title;
        public final String artist;
        public final String album;

        public CleanedMeta(String title, String artist, String album) {
            this.title = title;
            this.artist = artist;
            this.album = album;
        }
    }

    public static final class StreamCandidate {
        public final String url;
        public final boolean isOpus;
        public final int bitrate;

        public StreamCandidate(String url, boolean isOpus, int bitrate) {
            this.url = url;
            this.isOpus = isOpus;
            this.bitrate = bitrate;
        }
    }

    public static final class ResolvedStreamInfo {
        public final String title;
        public final String uploader;
        public final String thumbUrl;
        public final int durationSec;
        public final List<StreamCandidate> candidates;
        public final long expiresAt;

        ResolvedStreamInfo(String title, String uploader, String thumbUrl, int durationSec, List<StreamCandidate> candidates, long expiresAt) {
            this.title = title;
            this.uploader = uploader;
            this.thumbUrl = thumbUrl != null ? thumbUrl : "";
            this.durationSec = durationSec;
            this.candidates = candidates;
            this.expiresAt = expiresAt;
        }
    }

    private static final class SearchPageState {
        final SearchQueryHandler handler;
        final Page nextPage;
        final String kind;
        final String sourceTag;

        SearchPageState(SearchQueryHandler handler, Page nextPage, String kind, String sourceTag) {
            this.handler = handler;
            this.nextPage = nextPage;
            this.kind = kind;
            this.sourceTag = sourceTag;
        }
    }

    private static final class TabContinuation {
        final ListLinkHandler tab;
        final Page nextPage;

        TabContinuation(ListLinkHandler tab, Page nextPage) {
            this.tab = tab;
            this.nextPage = nextPage;
        }
    }

    private static final class ArtistAlbumsPageState {
        final String artistName;
        final String sourceTag;
        final Set<String> seenAlbums;
        final List<TabContinuation> tabQueue;
        SearchQueryHandler searchHandler;
        Page searchNextPage;

        ArtistAlbumsPageState(
                String artistName,
                String sourceTag,
                Set<String> seenAlbums,
                List<TabContinuation> tabQueue,
                SearchQueryHandler searchHandler,
                Page searchNextPage
        ) {
            this.artistName = artistName;
            this.sourceTag = sourceTag;
            this.seenAlbums = seenAlbums;
            this.tabQueue = tabQueue;
            this.searchHandler = searchHandler;
            this.searchNextPage = searchNextPage;
        }
    }

    private static final class PublishedTrack {
        final long mediaId;
        final String filePath;
        final String fileName;
        final String mime;
        final long size;

        PublishedTrack(long mediaId, String filePath, String fileName, String mime, long size) {
            this.mediaId = mediaId;
            this.filePath = filePath;
            this.fileName = fileName;
            this.mime = mime;
            this.size = size;
        }
    }

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectionPool(new ConnectionPool(6, 30, TimeUnit.SECONDS))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build();

    private volatile boolean initialized = false;
    private final ConcurrentHashMap<String, ResolvedStreamInfo> streamCache = new ConcurrentHashMap<>();
    private final Map<String, SearchPageState> searchPages = Collections.synchronizedMap(
            new LinkedHashMap<String, SearchPageState>(24, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SearchPageState> eldest) {
                    return size() > 40;
                }
            }
    );
    private final Map<String, ArtistAlbumsPageState> artistAlbumPages = Collections.synchronizedMap(
            new LinkedHashMap<String, ArtistAlbumsPageState>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ArtistAlbumsPageState> eldest) {
                    return size() > 24;
                }
            }
    );
    private static final String TAG_DOWNLOAD = "shard_dl";
    private static final ThreadLocal<Boolean> IN_DOWNLOAD = new ThreadLocal<>();

    private ShardYtEngine() {
    }

    public OkHttpClient getHttpClient() {
        return httpClient;
    }

    public synchronized void ensureInit() {
        if (initialized) return;
        NewPipe.init(new OkHttpNewPipeDownloader(httpClient));
        initialized = true;
    }

    public void resetConnections() {
        try {
            httpClient.connectionPool().evictAll();
        } catch (Throwable ignored) {
        }
    }

    public void cancelDownloadCalls() {
        try {
            for (Call c : httpClient.dispatcher().queuedCalls()) {
                if (TAG_DOWNLOAD.equals(c.request().tag())) c.cancel();
            }
            for (Call c : httpClient.dispatcher().runningCalls()) {
                if (TAG_DOWNLOAD.equals(c.request().tag())) c.cancel();
            }
        } catch (Throwable ignored) {
        }
    }

    private static final class OkHttpNewPipeDownloader extends Downloader {
        private final OkHttpClient client;

        OkHttpNewPipeDownloader(OkHttpClient client) {
            this.client = client;
        }

        @Override
        public Response execute(Request request) throws IOException, ReCaptchaException {
            okhttp3.Request.Builder builder = new okhttp3.Request.Builder().url(request.url());
            if (Boolean.TRUE.equals(IN_DOWNLOAD.get())) {
                builder.tag(TAG_DOWNLOAD);
            }
            boolean hasUa = false;
            Map<String, List<String>> reqHeaders = request.headers();
            if (reqHeaders != null) {
                for (Map.Entry<String, List<String>> entry : reqHeaders.entrySet()) {
                    String name = entry.getKey();
                    if (name == null || name.equalsIgnoreCase("Accept-Encoding")
                            || name.equalsIgnoreCase("Connection")) {
                        continue;
                    }
                    List<String> values = entry.getValue();
                    if (values == null || values.isEmpty()) continue;
                    if (name.equalsIgnoreCase("User-Agent")) hasUa = true;
                    builder.removeHeader(name);
                    for (String val : values) builder.addHeader(name, val);
                }
            }
            if (!hasUa) builder.header("User-Agent", USER_AGENT);

            String method = request.httpMethod();
            byte[] data = request.dataToSend();
            RequestBody body = null;
            if ("POST".equalsIgnoreCase(method)
                    || "PUT".equalsIgnoreCase(method)
                    || "PATCH".equalsIgnoreCase(method)) {
                body = RequestBody.create(data != null ? data : new byte[0], null);
            }
            builder.method(method, body);

            try (okhttp3.Response resp = client.newCall(builder.build()).execute()) {
                String latestUrl = resp.request().url().toString();
                if (resp.code() == 429) {
                    throw new ReCaptchaException("reCaptcha Challenge requested", latestUrl);
                }
                String bodyStr = resp.body() != null ? resp.body().string() : "";
                return new Response(
                        resp.code(),
                        resp.message(),
                        resp.headers().toMultimap(),
                        bodyStr,
                        latestUrl
                );
            }
        }
    }

    // --- УТИЛИТЫ И ЧИСТКА МЕТАДАННЫХ ---

    public File getRootMusicShardDir() {
        File ext = Environment.getExternalStorageDirectory();
        File musicCap = new File(ext, Environment.DIRECTORY_MUSIC);
        File musicLow = new File(ext, "music");
        File capShard = new File(musicCap, "shard");
        File lowShard = new File(musicLow, "shard");
        if (capShard.exists()) return capShard;
        if (lowShard.exists()) return lowShard;
        if (musicCap.exists()) return capShard;
        if (musicLow.exists()) return lowShard;
        return capShard;
    }

    public void ensureShardFolder() {
        try {
            File dir = getRootMusicShardDir();
            if (!dir.exists()) dir.mkdirs();
        } catch (Throwable ignored) {
        }
    }

    public static String pickBestThumbnail(List<Image> images) {
        if (images == null || images.isEmpty()) return "";
        String best = "";
        int bestScore = -1;
        for (Image img : images) {
            if (img == null || img.getUrl() == null || img.getUrl().isEmpty()) continue;
            int w = Math.max(0, img.getWidth());
            int h = Math.max(0, img.getHeight());
            int score;
            if (w > 0 && h > 0) {
                int size = Math.min(w, h);
                score = (size >= 200 && size <= 720) ? (10000 + size) : size;
                if (Math.abs(w - h) <= 40) score += 2000;
            } else {
                score = 500;
            }
            if (score > bestScore) {
                bestScore = score;
                best = img.getUrl();
            }
        }
        return best;
    }

    public static boolean isUnknownText(String s) {
        if (s == null) return true;
        String t = s.trim().toLowerCase(Locale.ROOT);
        return t.isEmpty()
                || t.equals("<unknown>")
                || t.equals("unknown")
                || t.equals("unknown artist")
                || t.equals("unknown album")
                || t.equals("неизвестный исполнитель")
                || t.equals("неизвестный альбом");
    }

    public static String stripJunkTags(String raw) {
        if (raw == null) return "";
        String s = PAT_SITE_JUNK.matcher(raw).replaceAll("");
        s = s.replaceAll("(?i)\\b(?:muzmo\\.ru|hitmos\\.org|hitmo\\.top|zaycev\\.net|drivemusic\\.club|mp3party\\.net)\\b", "");
        s = s.replaceAll("\\s+", " ").trim();
        while (s.endsWith("-") || s.endsWith("–") || s.endsWith("—") || s.endsWith("(") || s.endsWith("[")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    public static String cleanArtistName(String raw) {
        if (raw == null) return "Неизвестный исполнитель";
        String clean = raw.replaceAll("(?i)\\s*-\\s*Topic$", "").trim();
        clean = stripJunkTags(clean);
        if (isUnknownText(clean)) {
            return "Неизвестный исполнитель";
        }
        return clean;
    }

    public static String cleanAlbumName(String raw, String title, String artist, String playlist) {
        if (raw == null) return "";
        String clean = stripJunkTags(raw).trim();
        // Убираем префиксы вроде "Album - ..." или "album-..."
        clean = clean.replaceFirst("(?i)^album\\s*[-–—:]\\s*", "").trim();
        if (isUnknownText(clean)) return "";
        String low = clean.toLowerCase(Locale.ROOT);
        if (low.equals("shard") || low.equals("music") || low.equals("download") || low.equals("downloads")
                || low.equals("audio") || low.equals("telegram") || low.equals("bluetooth")
                || low.equals("album") || low.equals("albums") || low.equals("single") || low.startsWith("album-")) {
            return "";
        }
        if (playlist != null && !playlist.isEmpty() && low.equals(playlist.trim().toLowerCase(Locale.ROOT))) {
            return "";
        }
        if (title != null && low.equals(title.trim().toLowerCase(Locale.ROOT))) {
            return "";
        }
        if (artist != null && low.equals(artist.trim().toLowerCase(Locale.ROOT))) {
            return "";
        }
        return clean;
    }

    public static CleanedMeta cleanTrackMeta(String rawTitle, String rawArtist, String rawAlbum, String rawFileName, String playlist) {
        String artist = isUnknownText(rawArtist) ? "" : cleanArtistName(rawArtist);
        if ("Неизвестный исполнитель".equals(artist)) artist = "";

        String baseFile = "";
        if (rawFileName != null && !rawFileName.isEmpty()) {
            baseFile = rawFileName.replaceFirst("\\.[^/.]+$", "").replace('_', ' ');
            baseFile = baseFile.replaceFirst("^\\s*\\d{1,3}[\\s._-]+(?=[A-Za-zА-Яа-яЁё])", "");
            baseFile = stripJunkTags(baseFile);
        }

        String title = rawTitle != null ? stripJunkTags(rawTitle) : "";
        if (title.isEmpty()) title = baseFile;

        Matcher m = PAT_SEP.matcher(title);
        if (m.matches()) {
            String left = m.group(1).trim();
            String right = m.group(2).trim();
            if (!right.isEmpty()) {
                if (artist.isEmpty()) {
                    artist = cleanArtistName(left);
                    if ("Неизвестный исполнитель".equals(artist)) artist = left;
                    title = right;
                } else {
                    String lLow = left.toLowerCase(Locale.ROOT);
                    String aLow = artist.toLowerCase(Locale.ROOT);
                    if (lLow.equals(aLow) || lLow.contains(aLow) || aLow.contains(lLow)) {
                        title = right;
                    }
                }
            }
        }

        if (artist.isEmpty() && !baseFile.isEmpty()) {
            Matcher fm = PAT_SEP.matcher(baseFile);
            if (fm.matches()) {
                String left = fm.group(1).trim();
                String right = fm.group(2).trim();
                if (!left.isEmpty()) artist = cleanArtistName(left);
                if (title.equalsIgnoreCase(baseFile) && !right.isEmpty()) title = right;
            }
        }

        if (!artist.isEmpty() && !title.isEmpty()) {
            String aLow = artist.toLowerCase(Locale.ROOT);
            String tLow = title.toLowerCase(Locale.ROOT);
            if (tLow.startsWith(aLow)) {
                String rest = title.substring(artist.length()).trim();
                if (rest.startsWith("-") || rest.startsWith("–") || rest.startsWith("—")) {
                    String stripped = rest.substring(1).trim();
                    if (!stripped.isEmpty()) title = stripped;
                }
            }
        }

        if (title.isEmpty()) title = "Без названия";
        if (artist.isEmpty()) artist = "Неизвестный исполнитель";
        String album = cleanAlbumName(rawAlbum, title, artist, playlist);
        return new CleanedMeta(title, artist, album);
    }

    public static String sanitizeFileName(String raw, String fallback) {
        if (raw == null) return fallback;
        String clean = raw
                .replaceAll("[\\\\/:*?\"<>|]", "_")
                .replaceAll("\\.\\.+", "_")
                .replaceAll("\\s+", " ")
                .trim();
        if (clean.length() > 90) clean = clean.substring(0, 90).trim();
        return clean.isEmpty() ? fallback : clean;
    }

    public static String safeMsg(Throwable t) {
        if (t == null) return "Ошибка";
        String m = t.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : t.getClass().getSimpleName();
    }

    private String extractVideoId(String urlOrId) {
        if (urlOrId == null) return null;
        if (urlOrId.matches("^[A-Za-z0-9_-]{11}$")) return urlOrId;
        Matcher m = PAT_VIDEO_ID.matcher(urlOrId);
        return m.find() ? m.group(1) : null;
    }

    private String extractPlaylistId(String urlOrId) {
        if (urlOrId == null) return null;
        if (urlOrId.matches("^(?:OLAK|PL|RDCLAK|VL)[A-Za-z0-9_-]+$")) return urlOrId;
        Matcher m = PAT_PLAYLIST_ID.matcher(urlOrId);
        return m.find() ? m.group(1) : null;
    }

    private String extractChannelId(String urlOrId) {
        if (urlOrId == null) return null;
        if (urlOrId.matches("^UC[A-Za-z0-9_-]+$")) return urlOrId;
        Matcher m = PAT_CHANNEL_ID.matcher(urlOrId);
        return m.find() ? m.group(1) : null;
    }

    // --- ПОИСК, АЛЬБОМЫ, АВТОРЫ ---

    private JSONArray mapSearchInfoItems(List<InfoItem> rawItems, String kind, String sourceTag) throws Exception {
        JSONArray out = new JSONArray();
        if (rawItems == null) return out;
        Set<String> seen = new HashSet<>();

        for (InfoItem item : rawItems) {
            if (item == null) continue;
            if ("tracks".equals(kind) && item instanceof StreamInfoItem) {
                StreamInfoItem s = (StreamInfoItem) item;
                if (s.getStreamType() == StreamType.LIVE_STREAM
                        || s.getStreamType() == StreamType.AUDIO_LIVE_STREAM
                        || s.getDuration() <= 0) {
                    continue;
                }
                String vid = extractVideoId(s.getUrl());
                if (vid == null || !seen.add(vid)) continue;
                CleanedMeta meta = cleanTrackMeta(s.getName(), s.getUploaderName(), "", "", "");
                JSONObject o = new JSONObject();
                o.put("kind", "track");
                o.put("remoteId", vid);
                o.put("title", meta.title);
                o.put("artist", meta.artist);
                o.put("album", "");
                o.put("source", sourceTag);
                o.put("thumb", pickBestThumbnail(s.getThumbnails()));
                o.put("duration", s.getDuration());
                out.put(o);
            } else if ("albums".equals(kind) && item instanceof PlaylistInfoItem) {
                PlaylistInfoItem p = (PlaylistInfoItem) item;
                String pid = extractPlaylistId(p.getUrl());
                if (pid == null) pid = p.getUrl();
                if (pid == null || pid.isEmpty() || !seen.add(pid)) continue;
                JSONObject o = new JSONObject();
                o.put("kind", "album");
                o.put("id", pid);
                o.put("title", p.getName() != null ? p.getName().trim() : "Альбом");
                o.put("artist", cleanArtistName(p.getUploaderName()));
                o.put("source", sourceTag);
                o.put("thumb", pickBestThumbnail(p.getThumbnails()));
                o.put("count", p.getStreamCount() > 0 ? p.getStreamCount() : 0);
                out.put(o);
            } else if ("artists".equals(kind) && item instanceof ChannelInfoItem) {
                ChannelInfoItem c = (ChannelInfoItem) item;
                String cid = extractChannelId(c.getUrl());
                if (cid == null) cid = c.getUrl();
                if (cid == null || cid.isEmpty() || !seen.add(cid)) continue;
                JSONObject o = new JSONObject();
                o.put("kind", "artist");
                o.put("id", cid);
                o.put("name", cleanArtistName(c.getName()));
                o.put("source", sourceTag);
                o.put("thumb", pickBestThumbnail(c.getThumbnails()));
                o.put("subs", c.getSubscriberCount() > 0 ? c.getSubscriberCount() : 0);
                out.put(o);
            }
        }
        return out;
    }


    public JSONObject search(String query, String kind, String source) throws Exception {
        ensureInit();
        boolean isYtm = !"yt".equalsIgnoreCase(source);
        String sourceTag = isYtm ? "ytm" : "yt";
        String[] filters;
        if (isYtm) {
            if ("albums".equals(kind)) filters = new String[]{"music_albums", "music_playlists"};
            else if ("artists".equals(kind)) filters = new String[]{"music_artists", "channels"};
            else filters = new String[]{"music_songs", "music_videos"};
        } else {
            if ("albums".equals(kind)) filters = new String[]{"playlists"};
            else if ("artists".equals(kind)) filters = new String[]{"channels"};
            else filters = new String[]{"videos"};
        }

        JSONArray mapped = new JSONArray();
        SearchQueryHandler usedHandler = null;
        Page nextPage = null;
        String lastErr = null;

        for (String f : filters) {
            try {
                SearchQueryHandler handler = ServiceList.YouTube
                        .getSearchQHFactory()
                        .fromQuery(query.trim(), Collections.singletonList(f), "");
                SearchInfo info = SearchInfo.getInfo(ServiceList.YouTube, handler);
                JSONArray candidate = mapSearchInfoItems(info.getRelatedItems(), kind, sourceTag);
                if (candidate.length() > 0) {
                    mapped = candidate;
                    usedHandler = handler;
                    nextPage = info.getNextPage();
                    break;
                }
            } catch (Exception e) {
                lastErr = safeMsg(e);
            }
        }

        if (mapped.length() == 0 && lastErr != null) {
            throw new IOException("Поиск: " + lastErr);
        }

        JSONArray topAlbums = new JSONArray();

        String token = null;
        if (usedHandler != null && nextPage != null) {
            token = UUID.randomUUID().toString();
            searchPages.put(token, new SearchPageState(usedHandler, nextPage, kind, sourceTag));
        }

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("topAlbums", topAlbums);
        res.put("items", mapped);
        res.put("nextToken", token != null ? token : JSONObject.NULL);
        return res;
    }

    public JSONObject searchMore(String token) throws Exception {
        SearchPageState state = searchPages.get(token);
        if (state == null || state.nextPage == null) {
            JSONObject empty = new JSONObject();
            empty.put("ok", true);
            empty.put("items", new JSONArray());
            empty.put("nextToken", JSONObject.NULL);
            return empty;
        }
        ensureInit();
        ListExtractor.InfoItemsPage<InfoItem> page = SearchInfo.getMoreItems(
                ServiceList.YouTube, state.handler, state.nextPage);
        JSONArray mapped = mapSearchInfoItems(page.getItems(), state.kind, state.sourceTag);
        Page next = page.getNextPage();
        String nextToken = null;
        if (next != null) {
            nextToken = UUID.randomUUID().toString();
            searchPages.put(nextToken, new SearchPageState(state.handler, next, state.kind, state.sourceTag));
        }
        searchPages.remove(token);

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("items", mapped);
        res.put("nextToken", nextToken != null ? nextToken : JSONObject.NULL);
        return res;
    }

    public JSONObject fetchAlbum(String id, String sourceTag) throws Exception {
        ensureInit();
        String tag = "yt".equalsIgnoreCase(sourceTag) ? "yt" : "ytm";
        String url = id.startsWith("http://") || id.startsWith("https://")
                ? id
                : "https://www.youtube.com/playlist?list=" + id;
        PlaylistInfo info = PlaylistInfo.getInfo(ServiceList.YouTube, url);
        String albumTitle = info.getName() != null && !info.getName().trim().isEmpty()
                ? info.getName().trim() : "Альбом";
        String albumArtist = cleanArtistName(info.getUploaderName());
        String albumThumb = pickBestThumbnail(info.getThumbnails());

        List<StreamInfoItem> allItems = new ArrayList<>();
        if (info.getRelatedItems() != null) allItems.addAll(info.getRelatedItems());
        Page page = info.getNextPage();
        int extraPages = 0;
        while (page != null && extraPages < 20) {
            try {
                ListExtractor.InfoItemsPage<StreamInfoItem> more =
                        PlaylistInfo.getMoreItems(ServiceList.YouTube, url, page);
                if (more.getItems() != null) allItems.addAll(more.getItems());
                page = more.getNextPage();
            } catch (Exception ignored) {
                break;
            }
            extraPages++;
        }

        JSONArray tracks = new JSONArray();
        Set<String> seen = new HashSet<>();
        int num = 1;
        for (StreamInfoItem st : allItems) {
            if (st == null) continue;
            String vid = extractVideoId(st.getUrl());
            if (vid == null || !seen.add(vid)) continue;
            String rawUploader = (st.getUploaderName() != null && !st.getUploaderName().trim().isEmpty())
                    ? st.getUploaderName() : albumArtist;
            CleanedMeta meta = cleanTrackMeta(st.getName(), rawUploader, albumTitle, "", "");
            String thumb = pickBestThumbnail(st.getThumbnails());
            if (thumb.isEmpty()) thumb = albumThumb;

            JSONObject t = new JSONObject();
            t.put("remoteId", vid);
            t.put("title", meta.title);
            t.put("artist", meta.artist);
            t.put("album", meta.album);
            t.put("source", tag);
            t.put("thumb", thumb);
            t.put("trackNumber", num++);
            t.put("duration", st.getDuration() > 0 ? st.getDuration() : 0);
            tracks.put(t);
        }

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("id", id);
        res.put("title", albumTitle);
        res.put("artist", albumArtist);
        res.put("source", tag);
        res.put("thumb", albumThumb);
        res.put("tracks", tracks);
        return res;
    }

    public JSONObject fetchArtist(String id, String fallbackName, String sourceTag) throws Exception {
        ensureInit();
        String tag = "yt".equalsIgnoreCase(sourceTag) ? "yt" : "ytm";
        String url = id.startsWith("http://") || id.startsWith("https://")
                ? id
                : "https://www.youtube.com/channel/" + id;
        ChannelInfo info = ChannelInfo.getInfo(ServiceList.YouTube, url);
        String artistName = cleanArtistName(
                (info.getName() != null && !info.getName().trim().isEmpty())
                        ? info.getName()
                        : fallbackName
        );

        JSONArray albums = new JSONArray();
        JSONArray tracks = new JSONArray();
        Set<String> seenAlbums = new HashSet<>();
        Set<String> seenTracks = new HashSet<>();
        List<TabContinuation> albumContinuations = new ArrayList<>();
        SearchQueryHandler fallbackSearchHandler = null;
        Page fallbackSearchNext = null;

        List<ListLinkHandler> tabs = info.getTabs();
        if (tabs != null) {
            for (ListLinkHandler tab : tabs) {
                if (tab == null) continue;
                List<String> cfs = tab.getContentFilters();
                String tabType = (cfs != null && !cfs.isEmpty()) ? cfs.get(0).toLowerCase(Locale.ROOT) : "";
                boolean wantAlbums = tabType.contains("album")
                        || tabType.contains("playlist")
                        || tabType.contains("release");
                boolean wantTracks = tabType.contains("track")
                        || tabType.contains("video");
                if (!wantAlbums && !wantTracks) continue;

                try {
                    ChannelTabInfo tabInfo = ChannelTabInfo.getInfo(ServiceList.YouTube, tab);
                    List<InfoItem> items = tabInfo.getRelatedItems();
                    boolean foundAnyPlaylist = false;
                    if (items != null) {
                        for (InfoItem it : items) {
                            if (it instanceof PlaylistInfoItem) {
                                foundAnyPlaylist = true;
                                PlaylistInfoItem p = (PlaylistInfoItem) it;
                                String pid = extractPlaylistId(p.getUrl());
                                if (pid == null) pid = p.getUrl();
                                if (pid == null || !seenAlbums.add(pid)) continue;
                                JSONObject a = new JSONObject();
                                a.put("id", pid);
                                a.put("title", p.getName() != null ? p.getName().trim() : "Релиз");
                                a.put("artist", artistName);
                                a.put("source", tag);
                                a.put("thumb", pickBestThumbnail(p.getThumbnails()));
                                a.put("count", p.getStreamCount() > 0 ? p.getStreamCount() : 0);
                                albums.put(a);
                            } else if (it instanceof StreamInfoItem) {
                                StreamInfoItem s = (StreamInfoItem) it;
                                if (s.getDuration() <= 0) continue;
                                String vid = extractVideoId(s.getUrl());
                                if (vid == null || !seenTracks.add(vid)) continue;
                                CleanedMeta meta = cleanTrackMeta(s.getName(), artistName, "", "", "");
                                JSONObject tr = new JSONObject();
                                tr.put("remoteId", vid);
                                tr.put("title", meta.title);
                                tr.put("artist", meta.artist);
                                tr.put("album", "");
                                tr.put("source", tag);
                                tr.put("thumb", pickBestThumbnail(s.getThumbnails()));
                                tr.put("duration", s.getDuration());
                                tracks.put(tr);
                            }
                        }
                    }
                    if ((wantAlbums || foundAnyPlaylist) && tabInfo.getNextPage() != null) {
                        albumContinuations.add(new TabContinuation(tab, tabInfo.getNextPage()));
                    }
                } catch (Exception ignored) {
                }
            }
        }

        if (albums.length() == 0 && !artistName.equals("Неизвестный исполнитель")) {
            try {
                SearchQueryHandler handler = ServiceList.YouTube
                        .getSearchQHFactory()
                        .fromQuery(artistName, Collections.singletonList("music_albums"), "");
                SearchInfo sInfo = SearchInfo.getInfo(ServiceList.YouTube, handler);
                if (sInfo.getRelatedItems() != null) {
                    for (InfoItem it : sInfo.getRelatedItems()) {
                        if (it instanceof PlaylistInfoItem) {
                            PlaylistInfoItem p = (PlaylistInfoItem) it;
                            String pid = extractPlaylistId(p.getUrl());
                            if (pid == null) pid = p.getUrl();
                            if (pid == null || !seenAlbums.add(pid)) continue;
                            JSONObject a = new JSONObject();
                            a.put("id", pid);
                            a.put("title", p.getName() != null ? p.getName().trim() : "Релиз");
                            a.put("artist", cleanArtistName(
                                    p.getUploaderName() != null && !p.getUploaderName().isEmpty()
                                            ? p.getUploaderName() : artistName));
                            a.put("source", tag);
                            a.put("thumb", pickBestThumbnail(p.getThumbnails()));
                            a.put("count", p.getStreamCount() > 0 ? p.getStreamCount() : 0);
                            albums.put(a);
                        }
                    }
                }
                if (sInfo.getNextPage() != null) {
                    fallbackSearchHandler = handler;
                    fallbackSearchNext = sInfo.getNextPage();
                }
            } catch (Exception ignored) {
            }
        }

        String albumsNextToken = null;
        if (!albumContinuations.isEmpty() || (fallbackSearchHandler != null && fallbackSearchNext != null)) {
            albumsNextToken = UUID.randomUUID().toString();
            artistAlbumPages.put(albumsNextToken, new ArtistAlbumsPageState(
                    artistName, tag, seenAlbums, albumContinuations, fallbackSearchHandler, fallbackSearchNext
            ));
        }

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("id", id);
        res.put("name", artistName);
        res.put("albums", albums);
        res.put("tracks", tracks);
        res.put("albumsNextToken", albumsNextToken != null ? albumsNextToken : JSONObject.NULL);
        return res;
    }

    public JSONObject fetchArtistMoreAlbums(String token) throws Exception {
        ArtistAlbumsPageState state = token != null ? artistAlbumPages.get(token) : null;
        if (state == null) {
            JSONObject empty = new JSONObject();
            empty.put("ok", true);
            empty.put("albums", new JSONArray());
            empty.put("nextToken", JSONObject.NULL);
            return empty;
        }
        ensureInit();
        JSONArray added = new JSONArray();

        synchronized (state) {
            while (added.length() == 0 && !state.tabQueue.isEmpty()) {
                TabContinuation cont = state.tabQueue.remove(0);
                try {
                    ListExtractor.InfoItemsPage<InfoItem> page =
                            ChannelTabInfo.getMoreItems(ServiceList.YouTube, cont.tab, cont.nextPage);
                    if (page != null && page.getItems() != null) {
                        for (InfoItem it : page.getItems()) {
                            if (it instanceof PlaylistInfoItem) {
                                PlaylistInfoItem p = (PlaylistInfoItem) it;
                                String pid = extractPlaylistId(p.getUrl());
                                if (pid == null) pid = p.getUrl();
                                if (pid == null || !state.seenAlbums.add(pid)) continue;
                                JSONObject a = new JSONObject();
                                a.put("id", pid);
                                a.put("title", p.getName() != null ? p.getName().trim() : "Релиз");
                                a.put("artist", state.artistName);
                                a.put("source", state.sourceTag);
                                a.put("thumb", pickBestThumbnail(p.getThumbnails()));
                                a.put("count", p.getStreamCount() > 0 ? p.getStreamCount() : 0);
                                added.put(a);
                            }
                        }
                    }
                    if (page != null && page.getNextPage() != null) {
                        state.tabQueue.add(0, new TabContinuation(cont.tab, page.getNextPage()));
                    }
                } catch (Exception ignored) {
                }
            }

            if (added.length() == 0 && state.searchHandler != null && state.searchNextPage != null) {
                try {
                    ListExtractor.InfoItemsPage<InfoItem> page =
                            SearchInfo.getMoreItems(ServiceList.YouTube, state.searchHandler, state.searchNextPage);
                    if (page != null && page.getItems() != null) {
                        for (InfoItem it : page.getItems()) {
                            if (it instanceof PlaylistInfoItem) {
                                PlaylistInfoItem p = (PlaylistInfoItem) it;
                                String pid = extractPlaylistId(p.getUrl());
                                if (pid == null) pid = p.getUrl();
                                if (pid == null || !state.seenAlbums.add(pid)) continue;
                                JSONObject a = new JSONObject();
                                a.put("id", pid);
                                a.put("title", p.getName() != null ? p.getName().trim() : "Релиз");
                                a.put("artist", cleanArtistName(
                                        p.getUploaderName() != null && !p.getUploaderName().isEmpty()
                                                ? p.getUploaderName() : state.artistName));
                                a.put("source", state.sourceTag);
                                a.put("thumb", pickBestThumbnail(p.getThumbnails()));
                                a.put("count", p.getStreamCount() > 0 ? p.getStreamCount() : 0);
                                added.put(a);
                            }
                        }
                    }
                    state.searchNextPage = (page != null) ? page.getNextPage() : null;
                } catch (Exception ignored) {
                    state.searchNextPage = null;
                }
            }

            boolean hasMore = !state.tabQueue.isEmpty() || (state.searchHandler != null && state.searchNextPage != null);
            String nextToken = null;
            if (hasMore) {
                nextToken = UUID.randomUUID().toString();
                artistAlbumPages.put(nextToken, state);
            }
            artistAlbumPages.remove(token);

            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("albums", added);
            res.put("nextToken", nextToken != null ? nextToken : JSONObject.NULL);
            return res;
        }
    }

    // --- РАЗРЕШЕНИЕ АУДИОПОТОКОВ С КЭШЕМ ---

    public void evictStreamCache(String videoId) {
        if (videoId != null) streamCache.remove(videoId);
    }

    public ResolvedStreamInfo resolveAudioInfo(String videoId, boolean forceFresh) throws Exception {
        if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")) {
            throw new IOException("Неверный videoId");
        }
        long now = System.currentTimeMillis();
        if (!forceFresh) {
            ResolvedStreamInfo cached = streamCache.get(videoId);
            if (cached != null && cached.expiresAt > now && !cached.candidates.isEmpty()) {
                return cached;
            }
        }

        ensureInit();
        StreamInfo info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=" + videoId);
        List<StreamCandidate> candidates = extractStreamCandidates(info);
        if (candidates.isEmpty()) {
            throw new IOException("Нет доступных аудиопотоков");
        }

        if (streamCache.size() > 120) streamCache.clear();
        CleanedMeta meta = cleanTrackMeta(info.getName(), info.getUploaderName(), "", "", "");
        ResolvedStreamInfo resolved = new ResolvedStreamInfo(
                meta.title,
                meta.artist,
                pickBestThumbnail(info.getThumbnails()),
                (int) Math.max(0, info.getDuration()),
                candidates,
                now + STREAM_CACHE_TTL_MS
        );
        streamCache.put(videoId, resolved);
        return resolved;
    }

    private List<StreamCandidate> extractStreamCandidates(StreamInfo info) {
        List<StreamCandidate> m4a = new ArrayList<>();
        List<StreamCandidate> opus = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();

        List<AudioStream> audios = info.getAudioStreams();
        if (audios != null) {
            for (AudioStream a : audios) {
                if (a == null || !a.isUrl()) continue;
                if (a.getDeliveryMethod() != DeliveryMethod.PROGRESSIVE_HTTP) continue;
                String u = a.getContent();
                if (u == null || u.isEmpty() || !seenUrls.add(u)) continue;

                MediaFormat fmt = a.getFormat();
                String codec = a.getCodec() != null ? a.getCodec().toLowerCase(Locale.ROOT) : "";
                String mime = (fmt != null && fmt.getMimeType() != null) ? fmt.getMimeType().toLowerCase(Locale.ROOT) : "";
                int br = a.getAverageBitrate();

                if (fmt == MediaFormat.M4A || mime.contains("mp4") || codec.contains("mp4a")) {
                    m4a.add(new StreamCandidate(u, false, br));
                } else if (fmt == MediaFormat.WEBMA_OPUS
                        || fmt == MediaFormat.OPUS
                        || codec.contains("opus")
                        || mime.contains("webm")) {
                    opus.add(new StreamCandidate(u, true, br));
                }
            }
        }

        Comparator<StreamCandidate> byBitrateDesc = (a, b) -> Integer.compare(b.bitrate, a.bitrate);
        Collections.sort(m4a, byBitrateDesc);
        Collections.sort(opus, byBitrateDesc);

        List<StreamCandidate> ordered = new ArrayList<>(m4a.size() + opus.size() + 2);
        ordered.addAll(m4a);
        ordered.addAll(opus);

        if (ordered.isEmpty() && info.getVideoStreams() != null) {
            List<VideoStream> vids = new ArrayList<>();
            for (VideoStream v : info.getVideoStreams()) {
                if (v == null || !v.isUrl()) continue;
                if (v.getDeliveryMethod() != DeliveryMethod.PROGRESSIVE_HTTP) continue;
                if (v.getContent() == null || v.getContent().isEmpty()) continue;
                if (v.getFormat() == MediaFormat.MPEG_4) vids.add(v);
            }
            Collections.sort(vids, (a, b) -> Integer.compare(parseHeight(a.getResolution()), parseHeight(b.getResolution())));
            for (VideoStream v : vids) {
                if (seenUrls.add(v.getContent())) {
                    ordered.add(new StreamCandidate(v.getContent(), false, 128));
                }
            }
        }
        return ordered;
    }

    private int parseHeight(String res) {
        if (res == null) return 9999;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < res.length(); i++) {
            char c = res.charAt(i);
            if (Character.isDigit(c)) sb.append(c);
            else break;
        }
        if (sb.length() == 0) return 9999;
        try {
            return Integer.parseInt(sb.toString());
        } catch (NumberFormatException e) {
            return 9999;
        }
    }

    // --- НАДЁЖНОЕ ЧАНКОВОЕ СКАЧИВАНИЕ С ПРОГРЕССОМ ---

    private long downloadStreamVerified(
            String streamUrl,
            File targetFile,
            CancelCheck cancelCheck,
            AtomicReference<Call> activeCall,
            ProgressCallback progressCb
    ) throws IOException {
        long offset = 0;
        long totalLen = -1;
        int lastReportedPct = -1;

        try (FileOutputStream fos = new FileOutputStream(targetFile, false)) {
            byte[] ioBuf = new byte[16384];
            while (totalLen < 0 || offset < totalLen) {
                if (cancelCheck.isCancelled()) throw new IOException("CANCELLED");

                long rangeEnd = offset + CHUNK_SIZE - 1;
                if (totalLen > 0 && rangeEnd >= totalLen) rangeEnd = totalLen - 1;

                IOException lastErr = null;
                boolean chunkWritten = false;

                for (int attempt = 0; attempt < 3 && !chunkWritten; attempt++) {
                    if (cancelCheck.isCancelled()) throw new IOException("CANCELLED");
                    if (attempt > 0) {
                        try {
                            Thread.sleep(attempt * 500L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IOException("CANCELLED");
                        }
                    }

                    okhttp3.Request req = new okhttp3.Request.Builder()
                            .url(streamUrl)
                            .tag(TAG_DOWNLOAD)
                            .header("User-Agent", USER_AGENT)
                            .header("Accept", "*/*")
                            .header("Accept-Encoding", "identity")
                            .header("Range", "bytes=" + offset + "-" + rangeEnd)
                            .build();

                    Call call = httpClient.newCall(req);
                    activeCall.set(call);
                    try (okhttp3.Response resp = call.execute()) {
                        int code = resp.code();
                        if (code == 416 && offset > 0) {
                            totalLen = offset;
                            chunkWritten = true;
                            break;
                        }
                        if (code == 403 || code == 404 || code == 410) {
                            throw new IOException("HTTP " + code);
                        }
                        if (code != 200 && code != 206) {
                            throw new IOException("HTTP " + code);
                        }
                        String ct = resp.header("Content-Type");
                        if (ct != null && (ct.toLowerCase(Locale.ROOT).contains("text/html")
                                || ct.toLowerCase(Locale.ROOT).contains("application/json"))) {
                            throw new IOException("Сервер отдал не аудио");
                        }
                        if (resp.body() == null) throw new IOException("Пустой ответ");

                        if (code == 206) {
                            String cr = resp.header("Content-Range");
                            long expectedChunk = -1;
                            if (cr != null) {
                                Matcher m = PAT_CONTENT_RANGE.matcher(cr);
                                if (m.find()) {
                                    long crStart = Long.parseLong(m.group(1));
                                    long crEnd = Long.parseLong(m.group(2));
                                    long crTotal = Long.parseLong(m.group(3));
                                    if (crStart != offset) {
                                        throw new IOException("Сбилось смещение чанка");
                                    }
                                    totalLen = crTotal;
                                    expectedChunk = crEnd - crStart + 1;
                                }
                            }
                            if (expectedChunk < 0) {
                                long cl = resp.body().contentLength();
                                if (cl > 0) expectedChunk = cl;
                            }
                            if (expectedChunk > MAX_CHUNK_BYTES) {
                                throw new IOException("Слишком большой фрагмент");
                            }

                            ByteArrayOutputStream mem = new ByteArrayOutputStream(
                                    expectedChunk > 0 ? (int) expectedChunk : CHUNK_SIZE
                            );
                            try (InputStream is = resp.body().byteStream()) {
                                int n;
                                while ((n = is.read(ioBuf)) != -1) {
                                    if (cancelCheck.isCancelled()) {
                                        call.cancel();
                                        throw new IOException("CANCELLED");
                                    }
                                    if (mem.size() + n > MAX_CHUNK_BYTES) {
                                        call.cancel();
                                        throw new IOException("Переполнение буфера чанка");
                                    }
                                    mem.write(ioBuf, 0, n);
                                }
                            }
                            int got = mem.size();
                            if (got <= 0) {
                                if (offset > 0 && totalLen > 0 && offset >= totalLen) {
                                    chunkWritten = true;
                                    break;
                                }
                                throw new IOException("Пустой фрагмент");
                            }
                            if (expectedChunk > 0 && got != expectedChunk) {
                                throw new IOException("Обрыв фрагмента (" + got + "/" + expectedChunk + ")");
                            }

                            mem.writeTo(fos);
                            offset += got;
                            chunkWritten = true;
                            if (progressCb != null && totalLen > 0) {
                                int pct = (int) Math.min(96, Math.round((offset * 96.0) / totalLen));
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct;
                                    progressCb.onProgress(pct);
                                }
                            }
                        } else {
                            if (offset > 0) throw new IOException("Сервер сбросил Range");
                            long expectedTotal = resp.body().contentLength();
                            long readTotal = 0;
                            try (InputStream is = resp.body().byteStream()) {
                                int n;
                                while ((n = is.read(ioBuf)) != -1) {
                                    if (cancelCheck.isCancelled()) {
                                        call.cancel();
                                        throw new IOException("CANCELLED");
                                    }
                                    fos.write(ioBuf, 0, n);
                                    readTotal += n;
                                    if (progressCb != null && expectedTotal > 0) {
                                        int pct = (int) Math.min(96, Math.round((readTotal * 96.0) / expectedTotal));
                                        if (pct - lastReportedPct >= 4) {
                                            lastReportedPct = pct;
                                            progressCb.onProgress(pct);
                                        }
                                    }
                                }
                            }
                            if (expectedTotal > 0 && readTotal != expectedTotal) {
                                throw new IOException("Файл оборвался (" + readTotal + "/" + expectedTotal + ")");
                            }
                            offset = readTotal;
                            totalLen = readTotal;
                            chunkWritten = true;
                        }
                    } catch (IOException e) {
                        if ("CANCELLED".equals(e.getMessage()) || cancelCheck.isCancelled()) {
                            throw new IOException("CANCELLED");
                        }
                        if (e.getMessage() != null && (e.getMessage().contains("HTTP 403")
                                || e.getMessage().contains("HTTP 404")
                                || e.getMessage().contains("HTTP 410"))) {
                            throw e;
                        }
                        if (offset == 0 && targetFile.length() > 0) throw e;
                        lastErr = e;
                    } finally {
                        activeCall.compareAndSet(call, null);
                    }
                }

                if (!chunkWritten) {
                    throw lastErr != null ? lastErr : new IOException("Сбой загрузки фрагмента");
                }
            }
            fos.flush();
        }

        if (offset < 4096 || (totalLen > 0 && offset != totalLen)) {
            throw new IOException("Неполный аудиофайл");
        }
        return offset;
    }

    private boolean validateAudioFile(File file, int expectedDurationSec) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                android.media.MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    if (expectedDurationSec >= 20 && fmt.containsKey(android.media.MediaFormat.KEY_DURATION)) {
                        long durUs = fmt.getLong(android.media.MediaFormat.KEY_DURATION);
                        long actualSec = durUs / 1_000_000L;
                        if (actualSec > 0 && actualSec < (long) (expectedDurationSec * 0.45)) {
                            return false;
                        }
                    }
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            extractor.release();
        }
    }

    private void remuxAudio(File source, File target, boolean isOpus) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            extractor.setDataSource(source.getAbsolutePath());
            int audioTrack = -1;
            android.media.MediaFormat trackFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                android.media.MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    trackFormat = fmt;
                    break;
                }
            }
            if (audioTrack < 0 || trackFormat == null) throw new IOException("Аудиодорожка не найдена");
            extractor.selectTrack(audioTrack);
            int outputFormat = (isOpus && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ? MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
                    : MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;

            muxer = new MediaMuxer(target.getAbsolutePath(), outputFormat);
            int outTrack = muxer.addTrack(trackFormat);
            muxer.start();

            ByteBuffer buffer = ByteBuffer.allocate(MUXER_BUFFER_SIZE);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long lastPts = 0;
            while (true) {
                int sampleSize = extractor.readSampleData(buffer, 0);
                if (sampleSize < 0) break;
                long pts = extractor.getSampleTime();
                if (pts < 0 || pts < lastPts) pts = lastPts;
                lastPts = pts;
                int flags = (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                info.set(0, sampleSize, pts, flags);
                muxer.writeSampleData(outTrack, buffer, info);
                if (!extractor.advance()) break;
            }
            muxer.stop();
        } finally {
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Exception ignored) {
                }
            }
            extractor.release();
        }
    }

    private PublishedTrack publishToShardRoot(
            Context ctx, File readyFile, String fileName, String mime, String title, String artist, String album, int durationSec
    ) throws IOException {
        long size = readyFile.length();
        ensureShardFolder();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver cr = ctx.getContentResolver();
            Uri collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            String[] relCandidates = new String[]{Environment.DIRECTORY_MUSIC + "/shard", "music/shard"};
            for (String rel : relCandidates) {
                try {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Audio.Media.DISPLAY_NAME, fileName);
                    values.put(MediaStore.Audio.Media.TITLE, title);
                    values.put(MediaStore.Audio.Media.ARTIST, artist);
                    if (album != null && !album.isEmpty()) {
                        values.put(MediaStore.Audio.Media.ALBUM, album);
                    }
                    values.put(MediaStore.Audio.Media.MIME_TYPE, mime);
                    if (durationSec > 0) {
                        values.put(MediaStore.Audio.Media.DURATION, durationSec * 1000L);
                    }
                    values.put(MediaStore.Audio.Media.RELATIVE_PATH, rel);
                    values.put(MediaStore.Audio.Media.IS_PENDING, 1);

                    Uri uri = cr.insert(collection, values);
                    if (uri == null) continue;
                    try (OutputStream os = cr.openOutputStream(uri);
                         FileInputStream fis = new FileInputStream(readyFile)) {
                        if (os == null) throw new IOException("Не удалось открыть поток записи");
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = fis.read(buf)) != -1) os.write(buf, 0, n);
                        os.flush();
                    } catch (Exception e) {
                        try {
                            cr.delete(uri, null, null);
                        } catch (Exception ignored) {
                        }
                        throw e;
                    }
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.Audio.Media.IS_PENDING, 0);
                    cr.update(uri, done, null, null);

                    long mediaId = ContentUris.parseId(uri);
                    return new PublishedTrack(mediaId, null, fileName, mime, size);
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        File rootDir = getRootMusicShardDir();
        if (!rootDir.exists()) rootDir.mkdirs();
        File target = new File(rootDir, fileName);
        int copy = 1;
        String nameNoExt = fileName.contains(".") ? fileName.substring(0, fileName.lastIndexOf('.')) : fileName;
        String ext = fileName.contains(".") ? fileName.substring(fileName.lastIndexOf('.')) : "";
        while (target.exists()) {
            target = new File(rootDir, nameNoExt + " (" + (copy++) + ")" + ext);
        }
        try (FileInputStream fis = new FileInputStream(readyFile);
             FileOutputStream fos = new FileOutputStream(target)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) fos.write(buf, 0, n);
            fos.flush();
        }
        MediaScannerConnection.scanFile(ctx, new String[]{target.getAbsolutePath()}, new String[]{mime}, null);
        return new PublishedTrack(-1L, target.getAbsolutePath(), target.getName(), mime, target.length());
    }

    public JSONObject downloadAndPublish(
            Context ctx,
            String videoId,
            String reqTitle,
            String reqArtist,
            String reqAlbum,
            String reqThumb,
            int reqDuration,
            boolean forceFresh,
            CancelCheck cancelCheck,
            AtomicReference<Call> activeCall,
            ProgressCallback progressCb
    ) throws Exception {
        File workDir = new File(ctx.getCacheDir(), "shard-dl");
        if (!workDir.exists()) workDir.mkdirs();
        File srcFile = new File(workDir, videoId + ".src");
        File muxFile = new File(workDir, videoId + ".mux");

        IN_DOWNLOAD.set(Boolean.TRUE);
        try {
            if (progressCb != null) progressCb.onProgress(2);
            ResolvedStreamInfo info = resolveAudioInfo(videoId, forceFresh);
            if (cancelCheck.isCancelled()) throw new IOException("CANCELLED");

            CleanedMeta meta = cleanTrackMeta(
                    (reqTitle != null && !reqTitle.trim().isEmpty()) ? reqTitle : info.title,
                    (reqArtist != null && !reqArtist.trim().isEmpty()) ? reqArtist : info.uploader,
                    reqAlbum != null ? reqAlbum : "",
                    "",
                    ""
            );
            int expectedDur = reqDuration > 0 ? reqDuration : info.durationSec;
            String thumbUrl = (reqThumb != null && !reqThumb.isEmpty()) ? reqThumb : info.thumbUrl;

            StreamCandidate downloaded = null;
            StringBuilder errs = new StringBuilder();
            for (StreamCandidate cand : info.candidates) {
                if (cancelCheck.isCancelled()) throw new IOException("CANCELLED");
                if (srcFile.exists()) srcFile.delete();
                try {
                    downloadStreamVerified(cand.url, srcFile, cancelCheck, activeCall, progressCb);
                    if (!validateAudioFile(srcFile, expectedDur)) {
                        throw new IOException("Повреждённый контейнер");
                    }
                    downloaded = cand;
                    break;
                } catch (IOException e) {
                    if ("CANCELLED".equals(e.getMessage())) throw e;
                    if (errs.length() > 0) errs.append("; ");
                    errs.append(safeMsg(e));
                }
            }

            if (downloaded == null) {
                evictStreamCache(videoId);
                throw new IOException(errs.length() > 0 ? errs.toString() : "Не удалось скачать поток");
            }

            File readyFile = srcFile;
            String ext = downloaded.isOpus ? "webm" : "m4a";
            String mime = downloaded.isOpus ? "audio/webm" : "audio/mp4";

            boolean canRemux = !downloaded.isOpus || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
            if (canRemux) {
                if (muxFile.exists()) muxFile.delete();
                try {
                    remuxAudio(srcFile, muxFile, downloaded.isOpus);
                    if (muxFile.exists() && muxFile.length() > 4096 && validateAudioFile(muxFile, expectedDur)) {
                        readyFile = muxFile;
                        if (downloaded.isOpus) {
                            ext = "ogg";
                            mime = "audio/ogg";
                        } else {
                            ext = "m4a";
                            mime = "audio/mp4";
                        }
                    }
                } catch (Exception ignored) {
                    readyFile = srcFile;
                }
            }

            if (progressCb != null) progressCb.onProgress(98);

            String base = meta.artist.equals("Неизвестный исполнитель")
                    ? sanitizeFileName(meta.title, videoId)
                    : sanitizeFileName(meta.artist + " - " + meta.title, videoId);
            String fileName = base + "." + ext;

            PublishedTrack saved = publishToShardRoot(ctx, readyFile, fileName, mime, meta.title, meta.artist, meta.album, expectedDur);

            try {
                CoverArtManager.getInstance().saveDownloadedCover(ctx, saved.mediaId, videoId, thumbUrl, httpClient);
            } catch (Throwable ignored) {
            }

            if (progressCb != null) progressCb.onProgress(100);

            JSONObject res = new JSONObject();
            res.put("id", saved.mediaId > 0 ? ("m_" + saved.mediaId) : ("f_" + videoId));
            res.put("remoteId", videoId);
            res.put("mediaId", saved.mediaId);
            res.put("albumId", -1L);
            res.put("filePath", saved.filePath != null ? saved.filePath : "");
            res.put("fileName", saved.fileName);
            res.put("mime", saved.mime);
            res.put("size", saved.size);
            res.put("title", meta.title);
            res.put("artist", meta.artist);
            res.put("album", meta.album);
            res.put("thumb", thumbUrl != null ? thumbUrl : "");
            res.put("playlist", "");
            res.put("duration", expectedDur);
            res.put("addedAt", System.currentTimeMillis());
            return res;
        } finally {
            IN_DOWNLOAD.remove();
            if (srcFile.exists()) srcFile.delete();
            if (muxFile.exists()) muxFile.delete();
        }
    }
}

