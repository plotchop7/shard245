(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});

  function detectEnvironment() {
    const isNative = Boolean(global.ShardNative);
    return {
      mode: isNative ? 'native' : 'test',
      runtime: isNative ? 'android-bridge' : 'web',
      isNative
    };
  }

  const env = detectEnvironment();

  function isLocalAndroidHost() {
    return env.isNative && global.location && global.location.hostname === 'shard.local';
  }

  function decodeBase64Utf8(b64) {
    const binary = atob(String(b64 || ''));
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
    if (typeof TextDecoder !== 'undefined') {
      return new TextDecoder('utf-8').decode(bytes);
    }
    return decodeURIComponent(escape(binary));
  }

  function coverUrlForTrack(t, size = 220) {
    if (!t) return '/cover?ph=1';
    if (!t.isRemote && Number(t.mediaId) > 0) {
      let u = `/cover?mid=${encodeURIComponent(t.mediaId)}`;
      if (Number(t.albumId) > 0) u += `&aid=${encodeURIComponent(t.albumId)}`;
      if (t.remoteId) u += `&rid=${encodeURIComponent(t.remoteId)}`;
      if (size > 300) u += `&sz=${size}`;
      return u;
    }
    if (t.thumb) {
      let u = `/rcover?u=${encodeURIComponent(t.thumb)}`;
      if (size > 300) u += `&sz=${size}`;
      return u;
    }
    return '/cover?ph=1';
  }

  function coverUrlForThumb(url, size = 240) {
    if (!url) return '/cover?ph=1';
    let u = `/rcover?u=${encodeURIComponent(url)}`;
    if (size > 300) u += `&sz=${size}`;
    return u;
  }

  async function fetchLocalJson(path, timeoutMs = 28000) {
    const ctrl = typeof AbortController !== 'undefined' ? new AbortController() : null;
    const timer = ctrl ? setTimeout(() => ctrl.abort(), timeoutMs) : null;
    try {
      const res = await fetch(`${global.location.origin}${path}`, {
        signal: ctrl ? ctrl.signal : undefined
      });
      const data = await res.json().catch(() => null);
      if (!res.ok || !data || data.ok === false) {
        throw new Error((data && data.error) ? data.error : `HTTP ${res.status}`);
      }
      return data;
    } catch (err) {
      if (err && err.name === 'AbortError') throw new Error('Таймаут сети');
      throw err;
    } finally {
      if (timer) clearTimeout(timer);
    }
  }

  const Bridge = {
    env,
    isLocalAndroidHost,
    decodeBase64Utf8,
    coverUrlForTrack,
    coverUrlForThumb,

    async nativeYtSearch(query, kind, source = 'ytm') {
      if (!isLocalAndroidHost()) return { topAlbums: [], items: [], nextToken: null };
      return fetchLocalJson(
        `/ytsearch?q=${encodeURIComponent(query)}&kind=${encodeURIComponent(kind)}&source=${encodeURIComponent(source)}`
      );
    },

    async nativeYtSearchMore(token) {
      if (!isLocalAndroidHost()) return { items: [], nextToken: null };
      return fetchLocalJson(`/ytsearchmore?token=${encodeURIComponent(token)}`);
    },

    async nativeYtAlbum(id, source = 'ytm') {
      if (!isLocalAndroidHost()) return null;
      return fetchLocalJson(`/ytalbum?id=${encodeURIComponent(id)}&source=${encodeURIComponent(source)}`, 35000);
    },

    async nativeYtArtist(id, name = '', source = 'ytm') {
      if (!isLocalAndroidHost()) return null;
      return fetchLocalJson(`/ytartist?id=${encodeURIComponent(id)}&name=${encodeURIComponent(name)}&source=${encodeURIComponent(source)}`, 35000);
    },

    async nativeYtArtistMore(token) {
      if (!isLocalAndroidHost() || !token) return { albums: [], nextToken: null };
      return fetchLocalJson(`/ytartistmore?token=${encodeURIComponent(token)}`, 35000);
    },

    async fetchTrackPeaks(mediaId) {
      if (!isLocalAndroidHost() || !(Number(mediaId) > 0)) return null;
      try {
        const data = await fetchLocalJson(`/peaks?mid=${encodeURIComponent(mediaId)}`, 15000);
        return Array.isArray(data.peaks) ? data.peaks : null;
      } catch (_) {
        return null;
      }
    },

    async fetchLyrics(track) {
      if (!isLocalAndroidHost() || !track) return { found: false, synced: false, lines: [] };
      const q = `/lyrics?title=${encodeURIComponent(track.title || '')}`
        + `&artist=${encodeURIComponent(track.artist || '')}`
        + `&album=${encodeURIComponent(track.album || '')}`
        + `&dur=${encodeURIComponent(Math.round(Number(track.duration) || 0))}`
        + `&mid=${encodeURIComponent(Number(track.mediaId) || -1)}`;
      return fetchLocalJson(q, 20000);
    },

    enqueueNativeDownloads(items) {
      if (global.ShardNative && typeof global.ShardNative.enqueueDownloads === 'function') {
        global.ShardNative.enqueueDownloads(JSON.stringify(items || []));
      }
    },

    toggleNativeDownloadPause() {
      if (global.ShardNative && typeof global.ShardNative.toggleDownloadPause === 'function') {
        global.ShardNative.toggleDownloadPause();
      }
    },

    cancelNativeDownloads() {
      if (global.ShardNative && typeof global.ShardNative.cancelDownloads === 'function') {
        global.ShardNative.cancelDownloads();
      }
    },

    getNativeDownloadState() {
      if (global.ShardNative && typeof global.ShardNative.getDownloadState === 'function') {
        try { return JSON.parse(global.ShardNative.getDownloadState()); } catch (_) {}
      }
      return null;
    },

    async scanShardFolder() {
      if (!isLocalAndroidHost()) {
        return { playlists: [], tracks: [] };
      }
      const hasPerm = typeof global.ShardNative.hasPermission === 'function'
        ? Boolean(global.ShardNative.hasPermission()) : true;

      if (!hasPerm && typeof global.ShardNative.requestPermission === 'function') {
        const granted = await new Promise((resolve) => {
          const prev = global.onShardPermissionResult;
          global.onShardPermissionResult = (ok) => {
            global.onShardPermissionResult = prev;
            resolve(Boolean(ok));
          };
          global.ShardNative.requestPermission();
        });
        if (!granted) throw new Error('Нужно разрешение на доступ к аудиофайлам');
      }

      const raw = await fetchLocalJson('/library', 25000);

      const tracks = (Array.isArray(raw.tracks) ? raw.tracks : []).map((it) => ({
        id: `m_${it.mediaId}`,
        mediaId: Number(it.mediaId) || -1,
        albumId: Number(it.albumId) || -1,
        filePath: '',
        remoteId: null,
        isRemote: false,
        source: '',
        title: String(it.title || 'Без названия').trim(),
        artist: String(it.artist || 'Неизвестный исполнитель').trim(),
        album: String(it.album || '').trim(),
        thumb: '',
        playlist: String(it.playlist || ''),
        fileName: it.fileName || `track_${it.mediaId}`,
        size: Number(it.size) || 0,
        duration: Number(it.duration) || 0,
        addedAt: Number(it.addedAt) || 0
      }));

      const playlists = Array.isArray(raw.playlists) ? raw.playlists.map(String) : [];
      return { playlists, tracks };
    },

    setNativeQueue(tracks, startIndex = 0, autoplay = true, forceShuffle = null, queueSource = 'custom') {
      if (!global.ShardNative || typeof global.ShardNative.setQueue !== 'function') return;
      const compact = (tracks || []).map((t) => ({
        id: String(t.id || ''),
        mediaId: Number(t.mediaId) || -1,
        albumId: Number(t.albumId) || -1,
        filePath: String(t.filePath || ''),
        remoteId: String(t.remoteId || ''),
        isRemote: Boolean(t.isRemote),
        source: String(t.source || (t.isRemote ? 'ytm' : '')),
        title: String(t.title || 'Без названия'),
        artist: String(t.artist || ''),
        album: String(t.album || ''),
        thumb: String(t.thumb || ''),
        duration: Math.max(0, Math.round(Number(t.duration) || 0))
      }));
      const fs = typeof forceShuffle === 'boolean' ? (forceShuffle ? 1 : 0) : -1;
      global.ShardNative.setQueue(JSON.stringify(compact), Number(startIndex), Boolean(autoplay), fs, String(queueSource || 'custom'));
    },

    syncNativeLibrary(st) {
      if (!global.ShardNative || typeof global.ShardNative.syncLibrary !== 'function' || !st) return;
      const tracks = (st.trackOrder || []).map((id) => st.tracks[id]).filter(Boolean).map((t) => ({
        id: String(t.id || ''),
        mediaId: Number(t.mediaId) || -1,
        albumId: Number(t.albumId) || -1,
        filePath: String(t.filePath || ''),
        remoteId: String(t.remoteId || ''),
        isRemote: false,
        source: '',
        title: String(t.title || 'Без названия'),
        artist: String(t.artist || ''),
        album: String(t.album || ''),
        thumb: '',
        duration: Math.max(0, Math.round(Number(t.duration) || 0))
      }));
      const playlists = {};
      (st.playlists || []).forEach((p) => { playlists[p.name] = p.trackIds.slice(); });
      const albums = {};
      (st.localAlbums || []).forEach((a) => { albums[a.name] = a.trackIds.slice(); });
      global.ShardNative.syncLibrary(JSON.stringify({ tracks, playlists, albums }));
    },

    setCanGoBack(canGoBack) {
      if (global.ShardNative && typeof global.ShardNative.setCanGoBack === 'function') {
        try { global.ShardNative.setCanGoBack(Boolean(canGoBack)); } catch (_) {}
      }
    },

    jumpNativeQueue(index) {
      if (global.ShardNative && typeof global.ShardNative.jumpToQueueIndex === 'function') {
        global.ShardNative.jumpToQueueIndex(Number(index));
      }
    },

    getNativePlaybackState() {
      if (global.ShardNative && typeof global.ShardNative.getPlaybackState === 'function') {
        try { return JSON.parse(global.ShardNative.getPlaybackState()); } catch (_) {}
      }
      return null;
    },

    getNativeQueueState() {
      if (global.ShardNative && typeof global.ShardNative.getQueueState === 'function') {
        try { return JSON.parse(global.ShardNative.getQueueState()); } catch (_) {}
      }
      return { currentIndex: -1, tracks: [] };
    },

    setNativePlaying(play) {
      if (global.ShardNative && typeof global.ShardNative.setPlaying === 'function') {
        global.ShardNative.setPlaying(Boolean(play));
      }
    },

    cancelNativeLoading() {
      if (global.ShardNative && typeof global.ShardNative.cancelLoading === 'function') {
        global.ShardNative.cancelLoading();
      } else if (global.ShardNative && typeof global.ShardNative.setPlaying === 'function') {
        global.ShardNative.setPlaying(false);
      }
    },

    setSystemBarsInverted(inverted) {
      if (global.ShardNative && typeof global.ShardNative.setSystemBarsInverted === 'function') {
        try { global.ShardNative.setSystemBarsInverted(Boolean(inverted)); } catch (_) {}
      }
    },

    nextNative() {
      if (global.ShardNative && typeof global.ShardNative.nextTrack === 'function') {
        global.ShardNative.nextTrack();
      }
    },

    prevNative() {
      if (global.ShardNative && typeof global.ShardNative.prevTrack === 'function') {
        global.ShardNative.prevTrack();
      }
    },

    seekNative(posMs) {
      if (global.ShardNative && typeof global.ShardNative.seekTo === 'function') {
        global.ShardNative.seekTo(Math.max(0, Math.round(posMs || 0)));
      }
    },

    setNativeShuffle(shuffle) {
      if (global.ShardNative && typeof global.ShardNative.setShuffle === 'function') {
        global.ShardNative.setShuffle(Boolean(shuffle));
      }
    },

    cycleNativeRepeat() {
      if (global.ShardNative && typeof global.ShardNative.cycleRepeat === 'function') {
        global.ShardNative.cycleRepeat();
      }
    },

    haptic(level = 1) {
      if (global.ShardNative && typeof global.ShardNative.haptic === 'function') {
        try { global.ShardNative.haptic(level); } catch (_) {}
      }
    }
  };

  Shard.Bridge = Bridge;
})(window);
