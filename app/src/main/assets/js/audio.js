(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});
  const listeners = new Set();

  const snap = {
    isPlaying: false,
    isLoading: false,
    currentTime: 0,
    duration: 0,
    trackId: null,
    error: ''
  };

  function emit(type, payload) {
    listeners.forEach((fn) => {
      try { fn(type, payload); } catch (err) { console.error('[Shard.Audio]', err); }
    });
  }

  function applySnapshot(raw) {
    if (!raw || typeof raw !== 'object') return;
    snap.isPlaying = Boolean(raw.playing);
    snap.isLoading = Boolean(raw.loading);
    snap.trackId = (raw.track && raw.track.id) ? raw.track.id : null;
    if (!snap.trackId) {
      snap.currentTime = 0;
      snap.duration = 0;
      snap.error = '';
    } else {
      snap.currentTime = Number.isFinite(raw.position) ? raw.position : 0;
      if (Number.isFinite(raw.duration) && raw.duration >= 0) {
        snap.duration = raw.duration;
      }
      if (snap.isPlaying || snap.isLoading) snap.error = '';
    }
    Shard.Store.syncFromNativePlayback(raw);
    emit('state', { ...snap });
  }

  const AudioEngine = {
    init() {
      global.onShardPlaybackTick = (playing, posSec, durSec, loading) => {
        snap.isPlaying = Boolean(playing);
        snap.isLoading = Boolean(loading);
        snap.currentTime = Number.isFinite(posSec) ? posSec : 0;
        if (Number.isFinite(durSec) && durSec > 0) snap.duration = durSec;
        if (snap.isPlaying) snap.error = '';
        Shard.Store.setPosition(snap.currentTime);
        emit('time', { ...snap });
      };

      global.onShardPlaybackSnapshotB64 = (b64) => {
        try {
          applySnapshot(JSON.parse(Shard.Bridge.decodeBase64Utf8(b64)));
        } catch (_) {}
      };

      global.onShardPlaybackErrorB64 = (b64) => {
        snap.isPlaying = false;
        snap.isLoading = false;
        let msg = 'Ошибка воспроизведения';
        try { msg = Shard.Bridge.decodeBase64Utf8(b64); } catch (_) {}
        snap.error = msg;
        emit('error', { ...snap, message: msg });
      };

      this.syncFromNative(true);
    },

    syncFromNative(pushInitialShuffle = false) {
      const raw = Shard.Bridge.getNativePlaybackState();
      if (raw) {
        if (pushInitialShuffle && (!raw.queueLength || raw.queueLength === 0)) {
          const savedShuffle = Shard.Store.getState().playback.shuffle;
          if (savedShuffle !== Boolean(raw.shuffle)) {
            Shard.Bridge.setNativeShuffle(savedShuffle);
            raw.shuffle = savedShuffle;
          }
        }
        applySnapshot(raw);
      }
    },

    subscribe(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },

    getSnapshot() {
      return { ...snap };
    },

    setQueueAndPlay(rawTracks, startIndex = 0, opts = {}) {
      const { autoplay = true, forceShuffle = null, queueSource = 'custom' } = opts;
      const resolved = (rawTracks || [])
        .map((t) => Shard.Store.resolvePlayableTrack(t))
        .filter(Boolean);
      if (!resolved.length) return;

      snap.error = '';
      const target = startIndex >= 0 && startIndex < resolved.length ? resolved[startIndex] : resolved[0];
      if (target) {
        snap.trackId = target.id;
        snap.currentTime = 0;
        snap.duration = target.duration || 0;
        snap.isPlaying = Boolean(autoplay) && !target.isRemote;
        snap.isLoading = Boolean(target.isRemote);
      }

      Shard.Bridge.setNativeQueue(resolved, startIndex, autoplay, forceShuffle, queueSource);
      emit('state', { ...snap });
    },

    jumpToQueue(index) {
      snap.error = '';
      Shard.Bridge.haptic(1);
      Shard.Bridge.jumpNativeQueue(index);
    },

    play() {
      snap.error = '';
      Shard.Bridge.setNativePlaying(true);
    },

    pause() {
      Shard.Bridge.setNativePlaying(false);
    },

    cancelLoading() {
      snap.isLoading = false;
      snap.isPlaying = false;
      snap.error = '';
      Shard.Bridge.cancelNativeLoading();
      emit('state', { ...snap });
    },

    togglePlay() {
      Shard.Bridge.haptic(1);
      if (snap.isLoading) this.cancelLoading();
      else if (snap.isPlaying) this.pause();
      else this.play();
    },

    seek(seconds) {
      if (!Number.isFinite(snap.duration) || snap.duration <= 0) return;
      const target = Math.max(0, Math.min(seconds, snap.duration));
      snap.currentTime = target;
      Shard.Store.setPosition(target);
      Shard.Bridge.seekNative(target * 1000);
      emit('time', { ...snap });
    },

    seekRatio(ratio) {
      if (!Number.isFinite(snap.duration) || snap.duration <= 0) return;
      this.seek(Math.max(0, Math.min(1, ratio)) * snap.duration);
    },

    next() {
      snap.error = '';
      Shard.Bridge.haptic(1);
      Shard.Bridge.nextNative();
    },

    prev() {
      snap.error = '';
      Shard.Bridge.haptic(1);
      Shard.Bridge.prevNative();
    },

    toggleShuffle() {
      Shard.Bridge.haptic(1);
      const next = !Shard.Store.getState().playback.shuffle;
      Shard.Bridge.setNativeShuffle(next);
    },

    cycleRepeat() {
      Shard.Bridge.haptic(1);
      Shard.Bridge.cycleNativeRepeat();
    }
  };

  Shard.Audio = AudioEngine;
})(window);
