package com.shard.app;

import android.content.ContentUris;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;

public final class WaveformExtractor {
    private static final int BAR_COUNT = 50;
    private static final WaveformExtractor INSTANCE = new WaveformExtractor();

    public static WaveformExtractor getInstance() {
        return INSTANCE;
    }

    private final ConcurrentHashMap<Long, int[]> memCache = new ConcurrentHashMap<>();

    private WaveformExtractor() {
    }

    private File getPeaksDir(Context ctx) {
        File dir = new File(ctx.getApplicationContext().getFilesDir(), "peaks");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public JSONObject getPeaksJson(Context ctx, long mediaId) {
        JSONObject out = new JSONObject();
        try {
            if (mediaId <= 0) {
                out.put("ok", false);
                return out;
            }
            int[] peaks = memCache.get(mediaId);
            if (peaks == null) {
                peaks = readCachedPeaks(ctx, mediaId);
            }
            if (peaks == null) {
                peaks = analyzeLocalAudio(ctx, mediaId);
                if (peaks != null) {
                    writeCachedPeaks(ctx, mediaId, peaks);
                }
            }
            if (peaks != null && peaks.length == BAR_COUNT) {
                memCache.put(mediaId, peaks);
                JSONArray arr = new JSONArray();
                for (int v : peaks) arr.put(v);
                out.put("ok", true);
                out.put("peaks", arr);
                return out;
            }
            out.put("ok", false);
        } catch (Throwable ignored) {
            try { out.put("ok", false); } catch (Exception ignored2) {}
        }
        return out;
    }

    private int[] readCachedPeaks(Context ctx, long mediaId) {
        File f = new File(getPeaksDir(ctx), "m_" + mediaId + ".json");
        if (!f.exists() || f.length() <= 0 || f.length() > 8192) return null;
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
            JSONArray arr = new JSONArray(new String(baos.toByteArray(), StandardCharsets.UTF_8));
            if (arr.length() != BAR_COUNT) return null;
            int[] res = new int[BAR_COUNT];
            for (int i = 0; i < BAR_COUNT; i++) res[i] = arr.optInt(i, 20);
            return res;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void writeCachedPeaks(Context ctx, long mediaId, int[] peaks) {
        File dest = new File(getPeaksDir(ctx), "m_" + mediaId + ".json");
        try {
            JSONArray arr = new JSONArray();
            for (int v : peaks) arr.put(v);
            try (FileOutputStream fos = new FileOutputStream(dest)) {
                fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Быстрое сэмплирование реальной громкости (RMS) в 50 равномерных точках аудиофайла.
     */
    private int[] analyzeLocalAudio(Context ctx, long mediaId) {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId);
            extractor.setDataSource(ctx.getApplicationContext(), uri, null);

            int trackIdx = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIdx = i;
                    format = fmt;
                    break;
                }
            }
            if (trackIdx < 0 || format == null) return null;

            long durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                    ? format.getLong(MediaFormat.KEY_DURATION) : 0L;
            if (durationUs < 1_000_000L) return null;

            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime == null) return null;

            extractor.selectTrack(trackIdx);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            double[] rms = new double[BAR_COUNT];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            double maxRms = 1e-6;

            for (int b = 0; b < BAR_COUNT; b++) {
                long targetUs = (long) (((b + 0.5) / BAR_COUNT) * durationUs);
                extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                codec.flush();

                double sumSq = 0.0;
                long sampleCount = 0;
                int inputPackets = 0;
                int outputFrames = 0;
                boolean sawInputEos = false;

                // Декодируем короткое окно (до 4 пакетов / 6000 сэмплов) в этой точке трека
                for (int step = 0; step < 18 && sampleCount < 6000; step++) {
                    if (!sawInputEos && inputPackets < 5) {
                        int inIdx = codec.dequeueInputBuffer(4000);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                            if (inBuf != null) {
                                int sz = extractor.readSampleData(inBuf, 0);
                                if (sz < 0) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                    sawInputEos = true;
                                } else {
                                    long pts = Math.max(0, extractor.getSampleTime());
                                    codec.queueInputBuffer(inIdx, 0, sz, pts, 0);
                                    extractor.advance();
                                    inputPackets++;
                                }
                            }
                        }
                    }

                    int outIdx = codec.dequeueOutputBuffer(info, 4000);
                    if (outIdx >= 0) {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            ByteBuffer slice = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN);
                            int shorts = info.size / 2;
                            // Считаем RMS по каждому 2-му сэмплу для скорости
                            for (int s = 0; s < shorts; s += 2) {
                                short val = slice.getShort(s * 2);
                                double norm = val / 32768.0;
                                sumSq += norm * norm;
                                sampleCount++;
                            }
                            outputFrames++;
                        }
                        codec.releaseOutputBuffer(outIdx, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || outputFrames >= 4) {
                            break;
                        }
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && sawInputEos) {
                        break;
                    }
                }

                double val = sampleCount > 0 ? Math.sqrt(sumSq / sampleCount) : 0.0;
                rms[b] = val;
                if (val > maxRms) maxRms = val;
            }

            // Нормализуем громкость с мягкой компрессией (степень 0.72), чтобы тихие и громкие участки читались чётко
            int[] out = new int[BAR_COUNT];
            for (int b = 0; b < BAR_COUNT; b++) {
                double norm = rms[b] / maxRms;
                double curved = Math.pow(Math.max(0.0, Math.min(1.0, norm)), 0.72);
                int pct = (int) Math.round(14.0 + curved * 86.0);
                out[b] = Math.max(14, Math.min(100, pct));
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
            }
            try { extractor.release(); } catch (Throwable ignored) {}
        }
    }
}


