(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});

  const APP_VERSION = '2.4.5';

  const SORT_OPTIONS = [
    ['added', 'По дате'],
    ['title', 'Название'],
    ['artist', 'Исполнитель'],
    ['albums', 'Альбомы'],
    ['dur', 'Длительность'],
    ['size', 'Размер'],
    ['random', 'Вперемешку']
  ];

  const SOURCE_ORDER = ['ytm', 'yt', 'local'];
  const SOURCE_LABEL = { ytm: 'ytm', yt: 'yt', local: 'loc' };
  const SEARCH_TABS = ['tracks', 'albums', 'artists'];
  const SEARCH_TAB_LABELS = { tracks: 'Треки', albums: 'Альбомы', artists: 'Авторы' };
  const WAVE_COUNT = 50;

  const SVG_PLAY_PATH = '<path d="M8 5.4a1 1 0 0 1 1.52-.85l10.2 6.6a1 1 0 0 1 0 1.7l-10.2 6.6A1 1 0 0 1 8 18.6V5.4z"></path>';
  const SVG_DL_BOLD = '<svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.7" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3.5v12.5"></path><polyline points="6.5 10.8 12 16.3 17.5 10.8"></polyline><line x1="4.5" y1="20.5" x2="19.5" y2="20.5"></line></svg>';
  const SVG_PLAY_SM = `<svg width="16" height="16" viewBox="0 0 24 24" fill="currentColor">${SVG_PLAY_PATH}</svg>`;
  const SVG_PLAY_UNI = `<svg width="18" height="18" viewBox="0 0 24 24" fill="currentColor">${SVG_PLAY_PATH}</svg>`;
  const SVG_DOTS = '<svg width="18" height="18" viewBox="0 0 24 24" fill="currentColor"><circle class="loading-dot" cx="6" cy="12" r="2"></circle><circle class="loading-dot" cx="12" cy="12" r="2"></circle><circle class="loading-dot" cx="18" cy="12" r="2"></circle></svg>';
  const SVG_CHEVRON = '<svg class="sort-dropdown-chevron" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><polyline points="6 9 12 15 18 9"></polyline></svg>';
  const SVG_SORT_REV = '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="M8 5v14"></path><polyline points="4.5 8.5 8 5 11.5 8.5"></polyline><path d="M16 19V5"></path><polyline points="12.5 15.5 16 19 19.5 15.5"></polyline></svg>';

  const peaksCache = new Map();
  const lyricsCache = new Map();

  const ui = {
    openPlaylist: null,
    openLocalAlbum: null,
    plQuery: '',
    plSearchMode: false,
    plRandomSeed: 1,
    sortMenuOpen: false,
    isSeeking: false,
    seekRatioPreview: 0,
    libraryError: '',
    inlineSearchOpen: false,
    searchOpen: false,
    searchTab: 'tracks',
    searchQuery: '',
    searchMode: false,
    searchLoading: false,
    searchLoadingMore: false,
    searchError: '',
    searchResults: [],
    searchNextPage: null,
    searchReqId: 0,
    remoteView: null,
    lastDlRenderSig: '',
    lastDlSheetSig: '',
    lastQueueTracksSig: '',
    lastQueueCurIdx: -999,
    lastRenderedViewSig: '',
    preSearchScroll: 0,
    blockViewClickUntil: 0,
    sheetOpen: false,
    queueOpen: false,
    lyricsOpen: false,
    dlSheetOpen: false,
    inverted: false,
    waveTrackId: null,
    waveBasePeaks: Array(WAVE_COUNT).fill(18),
    wavePulseMode: false,
    wavePulseRaf: 0,
    lastCoverUrl: '',
    lastTrackId: null,
    lastPlayIconState: '',
    lastRepeatMode: -1,
    pendingTrackDir: 'fade',
    lyricsTrackId: null,
    lyricsData: null,
    lyricsLoading: false,
    lyricsActiveIdx: -1,
    lyricsBrowsingUntil: 0,
    activePaneIdx: 0,
    viewCleanupTimer: null,
    didInitialLibrarySync: false,
    snowEnabled: false,
    brandTapCount: 0,
    brandTapTimer: null,
    brandEasterTimer: null
  };

  // --- СТРОГИЙ АРБИТР ЖЕСТОВ: ОДИН ЖЕСТ НА КАСАНИЕ, БЕЗ ПЕРЕСКОКОВ ---
  const gesture = {
    owner: null,
    pointerId: null,
    activePointers: new Set(),
    mustLiftAll: false
  };

  function claimGesture(owner, pointerId = null) {
    if (gesture.mustLiftAll) return false;
    if (gesture.owner && gesture.owner !== owner) return false;
    gesture.owner = owner;
    gesture.pointerId = pointerId;
    return true;
  }

  function ownsGesture(owner, pointerId = null) {
    if (gesture.owner !== owner) return false;
    if (pointerId !== null && gesture.pointerId !== null && gesture.pointerId !== pointerId) return false;
    return true;
  }

  function releaseGesture(owner, requireLift = true) {
    if (gesture.owner !== owner) return;
    gesture.owner = null;
    gesture.pointerId = null;
    if (requireLift && gesture.activePointers.size > 0) {
      gesture.mustLiftAll = true;
    }
  }

  function forceResetGestures() {
    gesture.owner = null;
    gesture.pointerId = null;
    gesture.activePointers.clear();
    gesture.mustLiftAll = false;
  }

  const dom = {};
  const $ = (id) => document.getElementById(id);

  function activePane() {
    return dom.panes[ui.activePaneIdx];
  }

  function inactivePane() {
    return dom.panes[1 - ui.activePaneIdx];
  }

  function escapeHtml(str) {
    return String(str || '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function formatTime(sec) {
    if (!Number.isFinite(sec) || sec < 0) return '0:00';
    const total = Math.floor(sec);
    const m = Math.floor(total / 60);
    const s = total % 60;
    return `${m}:${String(s).padStart(2, '0')}`;
  }

  function formatTrackSub(t, includeDuration = true) {
    const parts = [];
    if (t && t.artist) parts.push(t.artist);
    if (t && t.album) parts.push(t.album);
    if (includeDuration && t && t.duration > 0) parts.push(formatTime(t.duration));
    return parts.join(' · ');
  }

  function isNewYearSeason() {
    const d = new Date();
    const m = d.getMonth(); // 0=Jan, 11=Dec
    const day = d.getDate();
    return (m === 11 && day >= 30) || (m === 0 && day <= 3);
  }

  function isNewYearWeek() {
    const d = new Date();
    const m = d.getMonth();
    const day = d.getDate();
    return (m === 11 && day >= 30) || (m === 0 && day <= 7);
  }

  function isNewYearPeak() {
    const d = new Date();
    const m = d.getMonth();
    const day = d.getDate();
    return (m === 11 && day === 31 && d.getHours() >= 22) || (m === 0 && day <= 1);
  }

  function focusInputAtEnd(inp) {
    if (!inp) return;
    inp.focus();
    const moveEnd = () => {
      try {
        const len = inp.value.length;
        inp.setSelectionRange(len, len);
        inp.scrollLeft = inp.scrollWidth;
      } catch (_) {}
    };
    moveEnd();
    requestAnimationFrame(moveEnd);
  }

  function parkCursorAtEnd(inp) {
    if (!inp) return;
    try {
      const len = inp.value.length;
      inp.setSelectionRange(len, len);
      inp.scrollLeft = inp.scrollWidth;
    } catch (_) {}
  }

  function searchActionBtnHtml(id, visible, isClear) {
    return `
      <button class="search-action ${visible ? 'visible' : ''} ${isClear ? 'is-clear' : ''}" id="${id}" type="button" aria-label="${isClear ? 'Очистить' : 'Найти'}">
        <svg class="ic-go" viewBox="0 0 24 24">
          <line x1="5" y1="12" x2="19" y2="12"></line>
          <polyline points="13 6 19 12 13 18"></polyline>
        </svg>
        <svg class="ic-clear" viewBox="0 0 24 24">
          <path d="m6 6 12 12M18 6 6 18"></path>
        </svg>
      </button>
    `;
  }

  function playIconPaths(isPlaying, isLoading) {
    if (isLoading) {
      return '<circle class="loading-dot" cx="6.5" cy="12" r="2"></circle><circle class="loading-dot" cx="12" cy="12" r="2"></circle><circle class="loading-dot" cx="17.5" cy="12" r="2"></circle>';
    }
    if (isPlaying) {
      return '<rect x="6" y="5" width="4" height="14" rx="1.2"></rect><rect x="14" y="5" width="4" height="14" rx="1.2"></rect>';
    }
    return SVG_PLAY_PATH;
  }

  function repeatIconPaths(mode) {
    const base = '<polyline points="17 1 21 5 17 9"></polyline><path d="M3 11V9a4 4 0 0 1 4-4h14"></path><polyline points="7 23 3 19 7 15"></polyline><path d="M21 13v2a4 4 0 0 1-4 4H3"></path>';
    if (mode === 1) {
      return base + '<path d="M12 9.5v5"></path><path d="M10.7 10.6 12 9.5"></path>';
    }
    return base;
  }

  function searchPlaceholderFor(source) {
    if (source === 'local' || ui.searchTab === 'tracks') return 'Поиск...';
    return `${SEARCH_TAB_LABELS[ui.searchTab] || 'Поиск'}...`;
  }

  function isEditingInput() {
    const el = document.activeElement;
    if (!el) return false;
    if (el === dom.inputTopbarSearch) return true;
    const pane = activePane();
    if (!pane || !pane.contains(el)) return false;
    return el.tagName === 'INPUT' || el.tagName === 'SELECT';
  }

  function canGoBackNow() {
    return Boolean(
      ui.dlSheetOpen || ui.lyricsOpen || ui.queueOpen || ui.sheetOpen ||
      ui.sortMenuOpen || ui.inlineSearchOpen || ui.searchOpen ||
      ui.openLocalAlbum || ui.openPlaylist
    );
  }

  function syncCanGoBack() {
    Shard.Bridge.setCanGoBack(canGoBackNow());
  }

  function pulseClass(el, cls, ms = 340) {
    if (!el) return;
    el.classList.remove(cls);
    void el.offsetWidth;
    el.classList.add(cls);
    clearTimeout(el._pulseT);
    el._pulseT = setTimeout(() => el.classList.remove(cls), ms);
  }

  function triggerSearchSlide(dir) {
    const body = $('search-body');
    if (!body || !dir) return;
    body.classList.remove('anim-slide-left', 'anim-slide-right', 'anim-swap');
    void body.offsetWidth;
    body.classList.add(dir === 'left' ? 'anim-slide-left' : (dir === 'right' ? 'anim-slide-right' : 'anim-swap'));
  }

  function launchSearchArrow() {
    const btn = $('btn-search-act');
    if (!btn || !btn.classList.contains('visible')) return;
    pulseClass(btn, 'is-launching', 340);
  }

  function playAllStartIndex(st) {
    return (st && st.playback && st.playback.shuffle) ? -1 : 0;
  }

  function cacheDom() {
    dom.appStage = $('app-stage');
    dom.topbarRow = $('topbar-row');
    dom.brandRefresh = $('brand-refresh');
    dom.brandName = $('brand-name');
    dom.brandSpark = $('brand-spark');
    dom.topbarSearchForm = $('topbar-search-form');
    dom.inputTopbarSearch = $('input-topbar-search');
    dom.btnTopbarSource = $('btn-topbar-source');
    dom.btnSearch = $('btn-search');
    dom.viewStage = $('view-stage');
    dom.panes = [$('view-pane-a'), $('view-pane-b')];

    dom.dlBar = $('dl-bar');
    dom.dlStatus = $('dl-status');
    dom.dlPct = $('dl-pct');
    dom.dlFill = $('dl-progress-fill');

    dom.dlSheet = $('dl-sheet');
    dom.dlSheetHead = $('dl-sheet-head');
    dom.dlSheetTitle = $('dl-sheet-title');
    dom.dlSheetList = $('dl-sheet-list');
    dom.btnDlToggle = $('btn-dl-toggle');
    dom.iconDlToggle = $('icon-dl-toggle');
    dom.btnDlCancel = $('btn-dl-cancel');

    dom.miniPlayer = $('mini-player');
    dom.miniInner = $('mini-inner');
    dom.miniProgressFill = $('mini-progress-fill');
    dom.miniCover = $('mini-cover');
    dom.miniTitle = $('mini-title');
    dom.miniSub = $('mini-sub');

    dom.backdrop = $('sheet-backdrop');
    dom.playerSheet = $('player-sheet');
    dom.sheetTop = $('sheet-top');
    dom.sheetCover = $('sheet-cover');
    dom.sheetTitle = $('sheet-title');
    dom.sheetSub = $('sheet-sub');
    dom.btnSheetPrev = $('btn-sheet-prev');
    dom.btnSheetPlay = $('btn-sheet-play');
    dom.iconSheetPlay = $('icon-sheet-play');
    dom.btnSheetNext = $('btn-sheet-next');

    dom.waveCapsule = $('wave-capsule');
    dom.waveTrack = $('wave-track');
    dom.waveBarsBg = $('wave-bars-bg');
    dom.waveBarsFg = $('wave-bars-fg');
    dom.waveCursor = $('wave-cursor');
    dom.timeCur = $('time-cur');
    dom.timeDur = $('time-dur');

    dom.btnShuffle = $('btn-shuffle');
    dom.btnRepeat = $('btn-repeat');
    dom.iconRepeat = $('icon-repeat');
    dom.btnLyrics = $('btn-lyrics');

    dom.queueSheet = $('queue-sheet');
    dom.queueHead = $('queue-head');
    dom.queueCount = $('queue-count');
    dom.queueList = $('queue-list');

    dom.lyricsSheet = $('lyrics-sheet');
    dom.lyricsHead = $('lyrics-head');
    dom.lyricsTitle = $('lyrics-title');
    dom.lyricsBody = $('lyrics-body');

    dom.snowCanvas = $('snow-canvas');
  }

  // --- ЛЁГКИЙ МОНОХРОМНЫЙ СНЕГ (ПАСХАЛКА 30 ДЕК – 3 ЯНВ + КОМАНДА snow) ---
  const snow = {
    raf: 0,
    flakes: [],
    lastTs: 0,
    ctx: null,
    w: 0,
    h: 0
  };

  function resizeSnow() {
    if (!dom.snowCanvas) return;
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    snow.w = window.innerWidth || 360;
    snow.h = window.innerHeight || 720;
    dom.snowCanvas.width = Math.round(snow.w * dpr);
    dom.snowCanvas.height = Math.round(snow.h * dpr);
    snow.ctx = dom.snowCanvas.getContext('2d');
    if (snow.ctx) snow.ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  }

  function initFlakes() {
    snow.flakes = [];
    for (let i = 0; i < 22; i++) {
      snow.flakes.push({
        x: Math.random() * snow.w,
        y: Math.random() * snow.h,
        r: 0.9 + Math.random() * 1.4,
        vy: 14 + Math.random() * 20,
        vx: -4 + Math.random() * 8,
        phase: Math.random() * Math.PI * 2,
        a: 0.14 + Math.random() * 0.28
      });
    }
  }

  function snowLoop(ts) {
    if (!ui.snowEnabled || document.hidden) {
      snow.raf = 0;
      return;
    }
    snow.raf = requestAnimationFrame(snowLoop);
    if (ts - snow.lastTs < 32) return; // ~30 fps для экономии батареи
    const dt = Math.min(0.08, (ts - snow.lastTs) / 1000 || 0.033);
    snow.lastTs = ts;
    const ctx = snow.ctx;
    if (!ctx) return;
    ctx.clearRect(0, 0, snow.w, snow.h);
    for (let i = 0; i < snow.flakes.length; i++) {
      const f = snow.flakes[i];
      f.y += f.vy * dt;
      f.x += (f.vx + Math.sin(ts * 0.0008 + f.phase) * 7) * dt;
      if (f.y > snow.h + 4) { f.y = -4; f.x = Math.random() * snow.w; }
      if (f.x < -6) f.x = snow.w + 4;
      if (f.x > snow.w + 6) f.x = -4;
      ctx.fillStyle = `rgba(255,255,255,${f.a.toFixed(2)})`;
      ctx.fillRect(f.x, f.y, f.r * 1.5, f.r * 1.5);
    }
  }

  function setSnowEnabled(on) {
    ui.snowEnabled = Boolean(on);
    if (dom.snowCanvas) dom.snowCanvas.classList.toggle('is-on', ui.snowEnabled);
    if (dom.brandSpark) dom.brandSpark.classList.toggle('is-on', ui.snowEnabled || isNewYearSeason());
    if (ui.snowEnabled) {
      resizeSnow();
      if (!snow.flakes.length) initFlakes();
      snow.lastTs = performance.now();
      if (!snow.raf) snow.raf = requestAnimationFrame(snowLoop);
    } else if (snow.raf) {
      cancelAnimationFrame(snow.raf);
      snow.raf = 0;
      if (snow.ctx) snow.ctx.clearRect(0, 0, snow.w, snow.h);
    }
  }

  function toggleInvertedTheme() {
    ui.inverted = !ui.inverted;
    document.documentElement.classList.toggle('is-inverted', ui.inverted);
    Shard.Bridge.setSystemBarsInverted(ui.inverted);
    Shard.Bridge.haptic(2);
  }

  function showBrandEasterMessage(text, ms = 2600) {
    if (!dom.brandName) return;
    clearTimeout(ui.brandEasterTimer);
    dom.brandName.style.opacity = '0';
    setTimeout(() => {
      dom.brandName.textContent = text;
      dom.brandName.classList.add('is-easter');
      dom.brandName.style.opacity = '1';
    }, 120);
    ui.brandEasterTimer = setTimeout(() => {
      dom.brandName.style.opacity = '0';
      setTimeout(() => {
        dom.brandName.textContent = 'shard';
        dom.brandName.classList.remove('is-easter');
        dom.brandName.style.opacity = '1';
      }, 140);
    }, ms);
  }

  // --- РЕАЛЬНАЯ ВОЛНОВАЯ ПОЛОСА ПРОКРУТКИ (50 ПОЛОСОК) ---
  function hashSeed(str) {
    let h = 2166136261 >>> 0;
    const s = String(str || 'shard');
    for (let i = 0; i < s.length; i++) {
      h ^= s.charCodeAt(i);
      h = Math.imul(h, 16777619) >>> 0;
    }
    return h || 1;
  }

  function makeFallbackPeaks(key) {
    let seed = hashSeed(key);
    const rawArr = [];
    let maxVal = 0.001;
    for (let i = 0; i < WAVE_COUNT; i++) {
      seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
      const r1 = (seed & 0xFFFF) / 0xFFFF;
      seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
      const r2 = (seed & 0xFFFF) / 0xFFFF;
      const env = 0.45 + 0.55 * Math.sin((i / (WAVE_COUNT - 1)) * Math.PI);
      const raw = (0.18 + ((r1 + r2) * 0.5) * 0.82) * (0.55 + 0.45 * env);
      rawArr.push(raw);
      if (raw > maxVal) maxVal = raw;
    }
    return rawArr.map((v) => Math.max(16, Math.min(100, Math.round((v / maxVal) * 100))));
  }

  function applyWaveformHeights(heights, storeBase = true) {
    if (!dom.waveBarsBg || !dom.waveBarsFg) return;
    if (storeBase) ui.waveBasePeaks = heights.slice();
    const layers = [dom.waveBarsBg, dom.waveBarsFg];
    layers.forEach((layer) => {
      if (layer.children.length !== WAVE_COUNT) {
        layer.innerHTML = heights.map((h) => `<span class="wave-bar" style="height:${h}%"></span>`).join('');
      } else {
        const bars = layer.children;
        for (let i = 0; i < WAVE_COUNT; i++) {
          bars[i].style.height = `${heights[i] || 20}%`;
        }
      }
    });
  }

  function syncWavePulseLoop() {
    const snap = Shard.Audio.getSnapshot();
    const shouldRun = ui.wavePulseMode && ui.sheetOpen && snap.isPlaying && !document.hidden;
    if (dom.sheetCover) dom.sheetCover.classList.toggle('is-pulse-mode', shouldRun);
    if (!shouldRun) {
      if (ui.wavePulseRaf) {
        cancelAnimationFrame(ui.wavePulseRaf);
        ui.wavePulseRaf = 0;
        applyWaveformHeights(ui.waveBasePeaks, false);
      }
      return;
    }
    if (ui.wavePulseRaf) return;
    let lastT = 0;
    const step = (ts) => {
      if (!ui.wavePulseMode || !ui.sheetOpen || !Shard.Audio.getSnapshot().isPlaying || document.hidden) {
        ui.wavePulseRaf = 0;
        applyWaveformHeights(ui.waveBasePeaks, false);
        return;
      }
      ui.wavePulseRaf = requestAnimationFrame(step);
      if (ts - lastT < 80) return;
      lastT = ts;
      const t = ts * 0.0045;
      const mod = ui.waveBasePeaks.map((h, i) => {
        const wave = Math.sin(t + i * 0.36) * 0.12 + Math.cos(t * 0.7 - i * 0.19) * 0.06;
        return Math.max(14, Math.min(100, Math.round(h * (1 + wave))));
      });
      applyWaveformHeights(mod, false);
    };
    ui.wavePulseRaf = requestAnimationFrame(step);
  }

  function loadWaveformForTrack(track) {
    const key = track ? String(track.id) : '__empty';
    if (ui.waveTrackId === key && dom.waveBarsBg.children.length === WAVE_COUNT) return;
    ui.waveTrackId = key;

    if (!track) {
      applyWaveformHeights(Array(WAVE_COUNT).fill(18));
      return;
    }

    const cached = peaksCache.get(key);
    if (cached) {
      applyWaveformHeights(cached);
      return;
    }

    applyWaveformHeights(makeFallbackPeaks(key));

    if (!track.isRemote && Number(track.mediaId) > 0) {
      Shard.Bridge.fetchTrackPeaks(track.mediaId).then((peaks) => {
        if (peaks && peaks.length === WAVE_COUNT) {
          peaksCache.set(key, peaks);
          if (ui.waveTrackId === key) {
            applyWaveformHeights(peaks);
          }
        }
      });
    }
  }

  function renderWaveformProgress(ratio) {
    const clamped = Math.max(0, Math.min(1, Number.isFinite(ratio) ? ratio : 0));
    const pct = clamped * 100;
    dom.miniProgressFill.style.width = `${pct}%`;
    dom.waveCursor.style.left = `${pct}%`;
    dom.waveBarsFg.style.clipPath = `inset(0 ${Math.max(0, 100 - pct)}% 0 0)`;
  }

  // --- СЛОИ ШТОРОК, ГЛУБИНА СЦЕНЫ И ПЛАШКА ЗАГРУЗКИ ---
  function setStageDepth(ratio, dragging = false) {
    if (!dom.appStage) return;
    const r = Math.max(0, Math.min(1, ratio));
    dom.appStage.classList.toggle('is-dragging', dragging);
    if (r <= 0.002) {
      dom.appStage.style.transform = '';
      dom.appStage.style.borderRadius = '';
      dom.appStage.style.opacity = '';
    } else {
      dom.appStage.style.transform = `scale(${(1 - r * 0.032).toFixed(4)}) translate3d(0, ${(r * 5).toFixed(1)}px, 0)`;
      dom.appStage.style.borderRadius = `${(r * 14).toFixed(1)}px`;
      dom.appStage.style.opacity = `${(1 - r * 0.24).toFixed(3)}`;
    }
  }

  function setBackdropLive(ratio, dragging = false) {
    const r = Math.max(0, Math.min(1, ratio));
    dom.backdrop.classList.toggle('is-dragging', dragging);
    if (dragging) {
      dom.backdrop.style.opacity = String(r);
      dom.backdrop.style.visibility = r > 0.005 ? 'visible' : 'hidden';
    } else {
      dom.backdrop.style.opacity = '';
      dom.backdrop.style.visibility = '';
    }
  }

  function syncSheetLayers() {
    const anyOpen = ui.sheetOpen || ui.queueOpen || ui.lyricsOpen || ui.dlSheetOpen;
    setBackdropLive(anyOpen ? 1 : 0, false);
    dom.backdrop.classList.toggle('is-open', anyOpen);
    dom.backdrop.setAttribute('aria-hidden', anyOpen ? 'false' : 'true');

    const tallOpen = ui.queueOpen || ui.lyricsOpen;
    dom.playerSheet.classList.toggle('is-behind', ui.sheetOpen && tallOpen);
    setStageDepth(anyOpen ? (tallOpen ? 1 : 0.72) : 0, false);

    dom.dlBar.classList.remove('is-elevated-player', 'is-elevated-tall', 'is-covered');
    if (tallOpen) {
      dom.dlBar.classList.add('is-elevated-tall');
    } else if (ui.sheetOpen) {
      dom.dlBar.classList.add('is-elevated-player');
    }
    if (ui.dlSheetOpen) {
      dom.dlBar.classList.add('is-covered');
    }
    syncWavePulseLoop();
    syncCanGoBack();
  }

  function openPlayerSheet(withHaptic = true) {
    const already = ui.sheetOpen;
    ui.sheetOpen = true;
    if (withHaptic && !already) Shard.Bridge.haptic(1);
    dom.playerSheet.classList.remove('is-dragging');
    dom.playerSheet.style.transform = '';
    dom.playerSheet.style.opacity = '';
    dom.playerSheet.classList.add('is-open');
    dom.playerSheet.setAttribute('aria-hidden', 'false');
    syncSheetLayers();
    renderDockMeta();
    renderDockTime(Shard.Audio.getSnapshot());
  }

  function closePlayerSheet(withHaptic = true) {
    if (!ui.sheetOpen) return;
    ui.sheetOpen = false;
    if (withHaptic) Shard.Bridge.haptic(1);
    dom.playerSheet.classList.remove('is-dragging', 'is-open', 'is-behind');
    dom.playerSheet.style.transform = '';
    dom.playerSheet.style.opacity = '';
    dom.playerSheet.setAttribute('aria-hidden', 'true');
    syncSheetLayers();
  }

  function openQueueSheet(withHaptic = true) {
    if (ui.lyricsOpen) closeLyricsSheet(false);
    const already = ui.queueOpen;
    ui.queueOpen = true;
    if (withHaptic && !already) Shard.Bridge.haptic(1);
    renderQueueList();
    dom.queueSheet.classList.remove('is-dragging');
    dom.queueSheet.style.transform = '';
    dom.queueSheet.style.opacity = '';
    dom.queueSheet.classList.add('is-open');
    dom.queueSheet.setAttribute('aria-hidden', 'false');
    syncSheetLayers();
    if (!already) {
      requestAnimationFrame(() => {
        const active = dom.queueList.querySelector('.track-row.is-playing');
        if (active) active.scrollIntoView({ block: 'center', behavior: 'instant' });
      });
    }
  }

  function closeQueueSheet(withHaptic = true) {
    if (!ui.queueOpen) return;
    ui.queueOpen = false;
    if (withHaptic) Shard.Bridge.haptic(1);
    dom.queueSheet.classList.remove('is-dragging', 'is-open');
    dom.queueSheet.style.transform = '';
    dom.queueSheet.style.opacity = '';
    dom.queueSheet.setAttribute('aria-hidden', 'true');
    syncSheetLayers();
  }

  function openLyricsSheet(withHaptic = true) {
    if (ui.queueOpen) closeQueueSheet(false);
    ui.lyricsOpen = true;
    if (withHaptic) Shard.Bridge.haptic(1);
    dom.lyricsSheet.classList.remove('is-dragging');
    dom.lyricsSheet.style.transform = '';
    dom.lyricsSheet.style.opacity = '';
    dom.lyricsSheet.classList.add('is-open');
    dom.lyricsSheet.setAttribute('aria-hidden', 'false');
    syncSheetLayers();
    ensureLyricsLoaded();
  }

  function closeLyricsSheet(withHaptic = true) {
    if (!ui.lyricsOpen) return;
    ui.lyricsOpen = false;
    if (withHaptic) Shard.Bridge.haptic(1);
    dom.lyricsSheet.classList.remove('is-dragging', 'is-open');
    dom.lyricsSheet.style.transform = '';
    dom.lyricsSheet.style.opacity = '';
    dom.lyricsSheet.setAttribute('aria-hidden', 'true');
    syncSheetLayers();
  }

  function openDlSheet(withHaptic = true) {
    const already = ui.dlSheetOpen;
    ui.dlSheetOpen = true;
    if (withHaptic && !already) Shard.Bridge.haptic(1);
    renderDlSheet();
    dom.dlSheet.classList.remove('is-dragging');
    dom.dlSheet.style.transform = '';
    dom.dlSheet.style.opacity = '';
    void dom.dlSheet.offsetHeight;
    dom.dlSheet.classList.add('is-open');
    dom.dlSheet.setAttribute('aria-hidden', 'false');
    syncSheetLayers();
  }

  function closeDlSheet(withHaptic = true) {
    if (!ui.dlSheetOpen) return;
    ui.dlSheetOpen = false;
    if (withHaptic) Shard.Bridge.haptic(1);
    dom.dlSheet.classList.remove('is-dragging', 'is-open');
    dom.dlSheet.style.transform = '';
    dom.dlSheet.style.opacity = '';
    dom.dlSheet.setAttribute('aria-hidden', 'true');
    syncSheetLayers();
  }

  // --- ВСТРОЕННЫЙ ПОИСК В ШАПКЕ И FLIP-ТРАНСФОРМАЦИЯ ---
  function hasExistingSearch() {
    return Boolean(ui.searchResults.length > 0 || ui.remoteView || ui.searchMode);
  }

  function syncTopbarSearchUi() {
    const source = Shard.Store.getState().settings.searchSource || 'ytm';
    dom.topbarSearchForm.classList.toggle('is-open', ui.inlineSearchOpen);
    dom.topbarSearchForm.setAttribute('aria-hidden', ui.inlineSearchOpen ? 'false' : 'true');
    dom.inputTopbarSearch.tabIndex = ui.inlineSearchOpen ? 0 : -1;
    dom.btnTopbarSource.tabIndex = ui.inlineSearchOpen ? 0 : -1;
    if (dom.topbarRow) dom.topbarRow.classList.toggle('has-inline-search', ui.inlineSearchOpen);
    dom.btnSearch.classList.toggle('is-active', ui.searchOpen || ui.inlineSearchOpen);
    if (ui.inlineSearchOpen) {
      dom.btnTopbarSource.textContent = SOURCE_LABEL[source] || 'ytm';
      dom.inputTopbarSearch.placeholder = searchPlaceholderFor(source);
      if (dom.inputTopbarSearch.value !== ui.searchQuery && document.activeElement !== dom.inputTopbarSearch) {
        dom.inputTopbarSearch.value = ui.searchQuery;
      }
    }
    syncCanGoBack();
  }

  function openInlineSearch() {
    ui.inlineSearchOpen = true;
    ui.sortMenuOpen = false;
    dom.topbarSearchForm.classList.remove('is-dragging');
    dom.topbarSearchForm.style.transform = '';
    dom.topbarSearchForm.style.opacity = '';
    syncTopbarSearchUi();
    setTimeout(() => {
      if (ui.inlineSearchOpen) focusInputAtEnd(dom.inputTopbarSearch);
    }, 60);
  }

  function closeInlineSearch(blurInput = true) {
    if (!ui.inlineSearchOpen) return;
    ui.inlineSearchOpen = false;
    dom.topbarSearchForm.classList.remove('is-dragging');
    dom.topbarSearchForm.style.transform = '';
    dom.topbarSearchForm.style.opacity = '';
    parkCursorAtEnd(dom.inputTopbarSearch);
    if (blurInput) dom.inputTopbarSearch.blur();
    syncTopbarSearchUi();
  }

  function flipSearchFromRect(fromRect) {
    const form = $('form-search');
    if (!form || !fromRect || fromRect.width < 12) return;
    const toRect = form.getBoundingClientRect();
    if (!toRect || toRect.width < 12) return;
    const dx = fromRect.left - toRect.left;
    const dy = fromRect.top - toRect.top;
    const sx = Math.max(0.3, fromRect.width / toRect.width);
    const sy = Math.max(0.5, fromRect.height / toRect.height);
    form.style.transition = 'none';
    form.style.transformOrigin = 'top left';
    form.style.transform = `translate3d(${dx}px, ${dy}px, 0) scale(${sx}, ${sy})`;
    void form.offsetWidth;
    form.style.transition = 'transform 320ms cubic-bezier(0.16, 1, 0.3, 1)';
    form.style.transform = 'translate3d(0, 0, 0) scale(1, 1)';
    setTimeout(() => {
      const f = $('form-search');
      if (f) {
        f.style.transition = '';
        f.style.transform = '';
        f.style.transformOrigin = '';
      }
    }, 340);
  }

  function handleEasterCommand(rawQuery) {
    const cmd = String(rawQuery || '').trim().toLowerCase();
    if (cmd === 'snow' || cmd === 'снег') {
      setSnowEnabled(!ui.snowEnabled);
      Shard.Bridge.haptic(2);
      showBrandEasterMessage(ui.snowEnabled ? 'снег включён ✦' : 'снег выключен');
      return true;
    }
    if (cmd === 'invert' || cmd === 'инверсия') {
      toggleInvertedTheme();
      return true;
    }
    return false;
  }

  // --- ТЕКСТ ПЕСНИ (LYRICS) ---
  function emptyLyricsMessage() {
    if (isNewYearSeason()) return 'Тишина перед Новым годом ✦';
    const hr = new Date().getHours();
    if (hr >= 0 && hr < 5) return 'Ночь. Тишина.';
    return 'Текст не найден';
  }

  async function ensureLyricsLoaded() {
    const track = Shard.Store.getCurrentTrack();
    dom.lyricsTitle.textContent = track ? track.title : 'Текст';
    if (!track) {
      ui.lyricsTrackId = null;
      ui.lyricsData = null;
      dom.lyricsBody.innerHTML = `<div class="empty-note">${emptyLyricsMessage()}</div>`;
      return;
    }

    if (ui.lyricsTrackId === track.id && (ui.lyricsData || ui.lyricsLoading)) {
      if (ui.lyricsData) renderLyricsContent();
      return;
    }

    ui.lyricsTrackId = track.id;
    ui.lyricsActiveIdx = -1;

    const cached = lyricsCache.get(track.id);
    if (cached) {
      ui.lyricsData = cached;
      ui.lyricsLoading = false;
      renderLyricsContent();
      return;
    }

    ui.lyricsData = null;
    ui.lyricsLoading = true;
    dom.lyricsBody.innerHTML = `<div class="empty-note">...</div>`;

    try {
      const data = await Shard.Bridge.fetchLyrics(track);
      lyricsCache.set(track.id, data);
      if (ui.lyricsTrackId === track.id) {
        ui.lyricsData = data;
        ui.lyricsLoading = false;
        renderLyricsContent();
      }
    } catch (_) {
      if (ui.lyricsTrackId === track.id) {
        ui.lyricsData = { found: false, synced: false, lines: [] };
        ui.lyricsLoading = false;
        renderLyricsContent();
      }
    }
  }

  function renderLyricsContent() {
    const data = ui.lyricsData;
    if (!data || !data.found || !Array.isArray(data.lines) || !data.lines.length) {
      dom.lyricsBody.innerHTML = `<div class="empty-note">Текст не найден</div>`;
      return;
    }
    if (data.synced) {
      dom.lyricsBody.innerHTML = data.lines.map((ln, idx) =>
        `<div class="lyric-line" data-lyric-time="${ln.time}" data-lyric-idx="${idx}">${escapeHtml(ln.text)}</div>`
      ).join('');
      syncLyricsPosition(Shard.Audio.getSnapshot().currentTime, true);
    } else {
      dom.lyricsBody.innerHTML = data.lines.map((ln) =>
        ln.text
          ? `<div class="lyric-line is-plain">${escapeHtml(ln.text)}</div>`
          : `<div style="height:10px;"></div>`
      ).join('');
    }
  }

  function syncLyricsPosition(posSec, forceScroll = false) {
    if (!ui.lyricsOpen || !ui.lyricsData || !ui.lyricsData.synced) return;
    const lines = ui.lyricsData.lines;
    if (!lines || !lines.length) return;

    let activeIdx = -1;
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].time >= 0 && lines[i].time <= posSec + 0.25) activeIdx = i;
      else break;
    }

    if (activeIdx === ui.lyricsActiveIdx && !forceScroll) return;
    ui.lyricsActiveIdx = activeIdx;

    const nodes = dom.lyricsBody.children;
    for (let i = 0; i < nodes.length; i++) {
      nodes[i].classList.toggle('is-active', i === activeIdx);
      nodes[i].classList.toggle('is-past', activeIdx >= 0 && i < activeIdx);
    }

    if (activeIdx >= 0 && nodes[activeIdx] && (forceScroll || Date.now() > ui.lyricsBrowsingUntil)) {
      nodes[activeIdx].scrollIntoView({ block: 'center', behavior: forceScroll ? 'instant' : 'smooth' });
    }
  }

  // --- ОЧЕРЕДЬ БЕЗ МИГАНИЙ И ПУСТОТЫ (DIFF-ОБНОВЛЕНИЕ БЕЗ ПЕРЕСБОРКИ ОБЛОЖЕК) ---
  function renderQueueList() {
    const q = Shard.Bridge.getNativeQueueState();
    const tracks = Array.isArray(q.tracks) ? q.tracks : [];
    const curIdx = Number.isFinite(q.currentIndex) ? q.currentIndex : -1;
    dom.queueCount.textContent = tracks.length ? `${curIdx >= 0 ? curIdx + 1 : 0} / ${tracks.length}` : '0';

    const tracksSig = tracks.map((t) => `${t.id}:${t.title}:${t.artist}:${t.duration}`).join('|');

    // Если вообще ничего не изменилось — не трогаем DOM (нулевое мигание!)
    if (tracksSig === ui.lastQueueTracksSig && curIdx === ui.lastQueueCurIdx) {
      return;
    }

    if (!tracks.length) {
      ui.lastQueueTracksSig = '';
      ui.lastQueueCurIdx = -1;
      dom.queueList.innerHTML = '';
      return;
    }

    // Если список треков тот же, сменился только curIdx — обновляем классы и заголовки на месте, НЕ убивая <img>!
    if (tracksSig === ui.lastQueueTracksSig) {
      const existingRows = Array.from(dom.queueList.querySelectorAll('.track-row[data-q-index]'));
      if (existingRows.length === tracks.length) {
        ui.lastQueueCurIdx = curIdx;
        dom.queueList.querySelectorAll('.sub-heading').forEach((h) => h.remove());
        const frag = document.createDocumentFragment();
        const mkHead = (txt) => {
          const d = document.createElement('div');
          d.className = 'sub-heading';
          d.textContent = txt;
          return d;
        };
        if (curIdx > 0) {
          frag.appendChild(mkHead(`Ранее (${curIdx})`));
          for (let i = 0; i < curIdx; i++) {
            const r = existingRows[i];
            r.classList.remove('is-playing');
            r.classList.add('is-past');
            frag.appendChild(r);
          }
        }
        if (curIdx >= 0 && curIdx < tracks.length) {
          frag.appendChild(mkHead('Сейчас'));
          const r = existingRows[curIdx];
          r.classList.add('is-playing');
          r.classList.remove('is-past');
          frag.appendChild(r);
        }
        const afterStart = curIdx >= 0 ? curIdx + 1 : 0;
        if (afterStart < tracks.length) {
          frag.appendChild(mkHead(`Далее (${tracks.length - afterStart})`));
          for (let i = afterStart; i < tracks.length; i++) {
            const r = existingRows[i];
            r.classList.remove('is-playing', 'is-past');
            frag.appendChild(r);
          }
        }
        dom.queueList.appendChild(frag);
        return;
      }
    }

    ui.lastQueueTracksSig = tracksSig;
    ui.lastQueueCurIdx = curIdx;

    const parts = [];
    if (curIdx > 0) {
      parts.push(`<div class="sub-heading">Ранее (${curIdx})</div>`);
      for (let i = 0; i < curIdx; i++) {
        parts.push(buildQueueRow(tracks[i], i, false, true));
      }
    }
    if (curIdx >= 0 && curIdx < tracks.length) {
      parts.push(`<div class="sub-heading">Сейчас</div>`);
      parts.push(buildQueueRow(tracks[curIdx], curIdx, true, false));
    }
    const afterStart = curIdx >= 0 ? curIdx + 1 : 0;
    if (afterStart < tracks.length) {
      parts.push(`<div class="sub-heading">Далее (${tracks.length - afterStart})</div>`);
      for (let i = afterStart; i < tracks.length; i++) {
        parts.push(buildQueueRow(tracks[i], i, false, false));
      }
    }
    dom.queueList.innerHTML = parts.join('');
  }

  function buildQueueRow(t, idx, isPlaying, isPast) {
    const cover = Shard.Bridge.coverUrlForTrack(t);
    const sub = formatTrackSub(t, true);
    return `
      <div class="track-row ${isPlaying ? 'is-playing' : ''} ${isPast ? 'is-past' : ''}" data-q-index="${idx}">
        <img class="row-cover art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async">
        <div class="row-main">
          <div class="row-title">${escapeHtml(t.title)}</div>
          <div class="row-sub">${escapeHtml(sub)}</div>
        </div>
      </div>
    `;
  }

  // --- ПЛАШКА И 30%-ШТОРКА ЗАГРУЗОК ---
  function renderDownloadBar() {
    const snap = Shard.Net.getDownloadSnapshot();
    if (!snap.isVisible) {
      dom.dlBar.classList.remove('is-visible');
      dom.dlBar.setAttribute('aria-hidden', 'true');
      if (ui.dlSheetOpen) closeDlSheet(false);
      return;
    }
    dom.dlBar.classList.add('is-visible');
    dom.dlBar.setAttribute('aria-hidden', 'false');

    if (!snap.running && snap.pending === 0 && snap.note) {
      dom.dlStatus.textContent = snap.note;
      dom.dlPct.textContent = '';
      dom.dlFill.style.width = '100%';
    } else {
      const total = Math.max(snap.total, 1);
      dom.dlStatus.textContent = snap.paused
        ? `Пауза · ${snap.done}/${total}`
        : `${snap.done}/${total}${snap.activeTitle ? ' · ' + snap.activeTitle : ''}`;
      dom.dlPct.textContent = snap.paused ? '' : `${snap.activeProgress || 0}%`;
      const overallPct = snap.total > 0
        ? Math.round(((snap.done + (snap.activeProgress || 0) / 100) / snap.total) * 100)
        : (snap.activeProgress || 0);
      dom.dlFill.style.width = `${Math.min(100, overallPct)}%`;
    }

    syncSheetLayers();
    if (ui.dlSheetOpen) renderDlSheet();
  }

  function renderDlSheet() {
    const snap = Shard.Net.getDownloadSnapshot();
    dom.dlSheetTitle.textContent = snap.total > 0
      ? `Загрузки · ${snap.done}/${snap.total}`
      : 'Загрузки';

    const hideToggle = (!snap.running && snap.pending === 0);
    dom.btnDlToggle.classList.toggle('is-hidden-smooth', hideToggle);
    dom.iconDlToggle.innerHTML = snap.paused
      ? SVG_PLAY_PATH
      : '<rect x="6" y="5" width="4" height="14" rx="1.2"></rect><rect x="14" y="5" width="4" height="14" rx="1.2"></rect>';

    if (!snap.items || !snap.items.length) {
      const emptySig = `empty:${snap.note || ''}`;
      if (ui.lastDlSheetSig !== emptySig) {
        ui.lastDlSheetSig = emptySig;
        dom.dlSheetList.innerHTML = snap.note
          ? `<div class="empty-note">${escapeHtml(snap.note)}</div>`
          : '';
      }
      return;
    }

    const listSig = snap.items.map((it) => `${it.remoteId}:${it.state}`).join('|');
    if (listSig === ui.lastDlSheetSig && dom.dlSheetList.children.length === snap.items.length) {
      snap.items.forEach((it, i) => {
        if (it.state !== 'active') return;
        const row = dom.dlSheetList.children[i];
        if (!row) return;
        const pct = Math.max(0, Math.min(100, Number(it.progress) || 0));
        const fill = row.querySelector('.dl-item-bar-fill');
        const pctEl = row.querySelector('.dl-item-pct');
        if (fill) fill.style.width = `${pct}%`;
        if (pctEl) pctEl.textContent = `${pct}%`;
      });
      return;
    }
    ui.lastDlSheetSig = listSig;

    dom.dlSheetList.innerHTML = snap.items.map((it) => {
      const cover = Shard.Bridge.coverUrlForThumb(it.thumb);
      const isActive = it.state === 'active';
      const pct = isActive ? Math.max(0, Math.min(100, Number(it.progress) || 0)) : 0;
      const pctLabel = isActive ? `${pct}%` : (it.state === 'paused' ? '' : '···');
      return `
        <div class="dl-item">
          <img class="row-cover art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async">
          <div class="dl-item-main">
            <div class="row-title">${escapeHtml(it.title)}</div>
            <div class="row-sub">${escapeHtml(it.artist || '')}</div>
            ${isActive ? `<div class="dl-item-bar"><div class="dl-item-bar-fill" style="width:${pct}%"></div></div>` : ''}
          </div>
          ${pctLabel ? `<div class="dl-item-pct">${pctLabel}</div>` : ''}
        </div>
      `;
    }).join('');
  }

  // --- ДОК И 30%-ПАНЕЛЬ ПЛЕЕРА ---
  function renderDockMeta() {
    const st = Shard.Store.getState();
    const track = Shard.Store.getCurrentTrack();
    const snap = Shard.Audio.getSnapshot();
    const isErr = Boolean(snap.error);
    const nextTrackId = track ? track.id : null;

    if (nextTrackId !== ui.lastTrackId) {
      const hadPrev = ui.lastTrackId !== null || nextTrackId !== null;
      ui.lastTrackId = nextTrackId;
      if (hadPrev) {
        const cls = ui.pendingTrackDir === 'next'
          ? 'track-enter-next'
          : (ui.pendingTrackDir === 'prev' ? 'track-enter-prev' : 'track-enter-fade');
        ui.pendingTrackDir = 'fade';
        pulseClass(dom.miniInner, cls, 300);
        if (ui.sheetOpen) pulseClass(dom.sheetTop, cls, 300);
      }
    }

    dom.miniPlayer.classList.toggle('has-track', Boolean(track));
    dom.miniSub.classList.toggle('is-error', isErr);
    dom.sheetSub.classList.toggle('is-error', isErr);

    const coverUrl = Shard.Bridge.coverUrlForTrack(track, 220);
    if (ui.lastCoverUrl !== coverUrl) {
      ui.lastCoverUrl = coverUrl;
      dom.miniCover.src = coverUrl;
      dom.sheetCover.src = coverUrl;
    }

    if (track) {
      dom.miniTitle.textContent = track.title;
      dom.sheetTitle.textContent = track.title;

      const metaSub = formatTrackSub(track, false) || track.artist || '';
      const srcTag = track.source || 'ytm';
      let subText = metaSub;
      if (isErr) {
        subText = snap.error;
      } else if (track.isRemote) {
        subText = metaSub ? `${srcTag} · ${metaSub}` : srcTag;
      }
      dom.miniSub.textContent = subText;
      dom.sheetSub.textContent = subText;
      loadWaveformForTrack(track);
    } else {
      dom.miniTitle.textContent = 'Ничего не играет';
      dom.sheetTitle.textContent = 'Ничего не играет';
      const emptySub = isErr ? snap.error : '';
      dom.miniSub.textContent = emptySub;
      dom.sheetSub.textContent = emptySub;
      loadWaveformForTrack(null);
    }

    const playKey = `${snap.isPlaying ? 1 : 0}:${snap.isLoading ? 1 : 0}`;
    if (ui.lastPlayIconState !== playKey) {
      ui.lastPlayIconState = playKey;
      dom.iconSheetPlay.innerHTML = playIconPaths(snap.isPlaying, snap.isLoading);
      pulseClass(dom.iconSheetPlay, 'icon-fade', 200);
    }

    dom.btnShuffle.classList.toggle('is-on', Boolean(st.playback.shuffle));
    dom.btnRepeat.classList.toggle('is-on', st.playback.repeatMode === 1);
    if (ui.lastRepeatMode !== st.playback.repeatMode) {
      const animateRep = ui.lastRepeatMode !== -1;
      ui.lastRepeatMode = st.playback.repeatMode;
      dom.iconRepeat.innerHTML = repeatIconPaths(st.playback.repeatMode);
      if (animateRep) pulseClass(dom.iconRepeat, 'icon-turn-once', 340);
    }

    syncWavePulseLoop();
    if (ui.queueOpen) renderQueueList();
    if (ui.lyricsOpen && track && ui.lyricsTrackId !== track.id) ensureLyricsLoaded();
  }

  function renderDockTime(snap) {
    const stTrack = Shard.Store.getCurrentTrack();
    const cur = snap ? snap.currentTime : (Shard.Store.getState().playback.position || 0);
    const dur = (snap && snap.duration > 0) ? snap.duration : (stTrack ? stTrack.duration : 0);
    dom.timeDur.textContent = formatTime(dur);
    if (ui.isSeeking) {
      dom.timeCur.textContent = formatTime(ui.seekRatioPreview * dur);
      renderWaveformProgress(ui.seekRatioPreview);
    } else {
      dom.timeCur.textContent = formatTime(cur);
      const ratio = dur > 0 ? Math.min(1, cur / dur) : 0;
      renderWaveformProgress(ratio);
      syncLyricsPosition(cur, false);
    }
  }

  function isTrackCurrentlyPlaying(track, st) {
    const cur = Shard.Store.getCurrentTrack();
    if (!cur || !track) return false;
    if (cur.id === track.id) return true;
    if (track.remoteId && isRemotePlaying(track.remoteId, st)) return true;
    return false;
  }

  function isRemotePlaying(remoteId, st) {
    const cur = Shard.Store.getCurrentTrack();
    if (!cur || !remoteId) return false;
    return cur.remoteId === remoteId || cur.id === `yt_${remoteId}` || cur.id === st.remoteToLocal[remoteId];
  }

  function updatePlayingHighlight() {
    const pane = activePane();
    if (!pane) return;
    const st = Shard.Store.getState();
    const cur = Shard.Store.getCurrentTrack();
    const curId = cur ? cur.id : null;
    const curRemoteId = cur ? (cur.remoteId || null) : null;

    pane.querySelectorAll('.track-row[data-track-id], .track-row[data-remote-id]').forEach((el) => {
      const tid = el.dataset.trackId;
      const rid = el.dataset.remoteId;
      const shouldPlay = Boolean((tid && curId && tid === curId) || (rid && (curId || curRemoteId) && isRemotePlaying(rid, st)));
      el.classList.toggle('is-playing', shouldPlay);
    });
  }

  // --- СОРТИРОВКА И ФИЛЬТРАЦИЯ ПЛЕЙЛИСТА ---
  function getFilteredPlaylistIds(pl, st) {
    let ids = pl.trackIds.filter((id) => Boolean(st.tracks[id]));
    const q = ui.plQuery.trim().toLowerCase();
    if (q) {
      ids = ids.filter((id) => {
        const t = st.tracks[id];
        return t.title.toLowerCase().includes(q)
          || t.artist.toLowerCase().includes(q)
          || (t.album && t.album.toLowerCase().includes(q));
      });
    }
    return ids;
  }

  function getPlaylistAlbumsLayout(pl, st) {
    const ids = getFilteredPlaylistIds(pl, st);
    const rev = Boolean(st.settings.playlistSortRev);
    const map = new Map();
    const looseIds = [];

    ids.forEach((id) => {
      const t = st.tracks[id];
      const albName = t && t.album ? t.album.trim() : '';
      if (!albName) {
        looseIds.push(id);
        return;
      }
      const key = albName.toLowerCase();
      if (!map.has(key)) {
        map.set(key, {
          name: albName,
          artist: t.artist || '',
          sampleTrack: t,
          trackIds: []
        });
      }
      map.get(key).trackIds.push(id);
    });

    const dir = rev ? -1 : 1;
    const albums = Array.from(map.values()).sort((a, b) => dir * a.name.localeCompare(b.name, 'ru'));
    looseIds.sort((aId, bId) => dir * st.tracks[aId].title.localeCompare(st.tracks[bId].title, 'ru'));

    const allOrderedIds = [];
    albums.forEach((a) => {
      a.trackIds.forEach((id) => allOrderedIds.push(id));
    });
    looseIds.forEach((id) => allOrderedIds.push(id));

    return { albums, looseIds, allOrderedIds };
  }

  function getSortedPlaylistIds(pl, st) {
    const mode = st.settings.playlistSort || 'added';
    const rev = Boolean(st.settings.playlistSortRev);
    if (mode === 'albums') {
      return getPlaylistAlbumsLayout(pl, st).allOrderedIds;
    }

    const ids = getFilteredPlaylistIds(pl, st);
    if (mode === 'random') {
      const copy = ids.slice();
      let seed = ui.plRandomSeed ^ (rev ? 0x9e3779b9 : 0);
      for (let i = copy.length - 1; i > 0; i--) {
        seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
        const j = seed % (i + 1);
        const tmp = copy[i];
        copy[i] = copy[j];
        copy[j] = tmp;
      }
      return copy;
    }

    const dir = rev ? -1 : 1;
    return ids.slice().sort((aId, bId) => {
      const a = st.tracks[aId];
      const b = st.tracks[bId];
      let cmp = 0;
      switch (mode) {
        case 'title':
          cmp = a.title.localeCompare(b.title, 'ru');
          break;
        case 'artist':
          cmp = a.artist.localeCompare(b.artist, 'ru') || a.title.localeCompare(b.title, 'ru');
          break;
        case 'dur':
          cmp = (a.duration || 0) - (b.duration || 0);
          break;
        case 'size':
          cmp = (b.size || 0) - (a.size || 0);
          break;
        case 'added':
        default:
          cmp = (b.addedAt || 0) - (a.addedAt || 0);
          break;
      }
      return cmp * dir;
    });
  }

  function getSortLabel(mode) {
    const found = SORT_OPTIONS.find(([val]) => val === mode);
    return found ? found[1] : 'По дате';
  }

  function buildTrackRow(t, idx, curId, action) {
    const cover = Shard.Bridge.coverUrlForTrack(t);
    const sub = formatTrackSub(t, true);
    return `
      <div class="track-row ${t.id === curId ? 'is-playing' : ''}" data-action="${action}" data-index="${idx}" data-track-id="${escapeHtml(t.id)}">
        <img class="row-cover art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async">
        <div class="row-main">
          <div class="row-title">${escapeHtml(t.title)}</div>
          <div class="row-sub">${escapeHtml(sub)}</div>
        </div>
      </div>
    `;
  }

  // --- ГЛАВНЫЙ ЭКРАН ---
  function renderHomeHtml(st) {
    if (ui.libraryError && !st.trackOrder.length) {
      return `
        <div class="empty-note">
          ${escapeHtml(ui.libraryError)}
          <div style="margin-top:14px;">
            <button class="btn btn--primary" data-action="retry-scan">Повторить</button>
          </div>
        </div>
      `;
    }

    const curId = st.playback.currentTrackId;
    const stripHtml = st.playlists.length
      ? `
        <div class="pl-strip">
          ${st.playlists.map((pl) => `
            <div class="pl-card" data-action="open-pl" data-pl="${encodeURIComponent(pl.name)}">
              <div class="pl-card-title">${escapeHtml(pl.name)}</div>
              <div class="pl-card-foot">
                <span class="pl-card-count">${pl.trackIds.length} тр.</span>
                <div class="pl-card-btns">
                  <button class="pl-mini-btn" data-action="play-pl-shuffle" data-pl="${encodeURIComponent(pl.name)}" aria-label="Вперемешку">
                    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round">
                      <polyline points="16 3 21 3 21 8"></polyline>
                      <line x1="4" y1="20" x2="21" y2="3"></line>
                      <polyline points="21 16 21 21 16 21"></polyline>
                      <line x1="15" y1="15" x2="21" y2="21"></line>
                      <line x1="4" y1="4" x2="9" y2="9"></line>
                    </svg>
                  </button>
                  <button class="pl-mini-btn pl-mini-btn--play" data-action="play-pl-order" data-pl="${encodeURIComponent(pl.name)}" aria-label="Играть">
                    ${SVG_PLAY_SM}
                  </button>
                </div>
              </div>
            </div>
          `).join('')}
        </div>
      `
      : '';

    const listHtml = st.trackOrder.length
      ? `<div class="list">${st.trackOrder.map((id, idx) => buildTrackRow(st.tracks[id], idx, curId, 'play-all')).join('')}</div>`
      : '';

    return `${stripHtml}${listHtml}`;
  }

  // --- ЭКРАН ПЛЕЙЛИСТА ---
  function buildPlaylistContentHtml(pl, st) {
    const mode = st.settings.playlistSort || 'added';
    const curId = st.playback.currentTrackId;
    const hasQuery = Boolean(ui.plQuery.trim());

    if (mode === 'albums') {
      const { albums, looseIds } = getPlaylistAlbumsLayout(pl, st);
      if (!albums.length && !looseIds.length) {
        return `<div class="empty-note">${hasQuery ? 'Ничего не найдено' : ''}</div>`;
      }
      const albHtml = albums.length
        ? `<div class="list">${albums.map((alb, aIdx) => {
            const cover = Shard.Bridge.coverUrlForTrack(alb.sampleTrack);
            return `
              <div class="track-row track-row--featured">
                <img class="row-cover row-cover--lg art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async" data-action="open-pl-album" data-idx="${aIdx}">
                <div class="row-main" data-action="open-pl-album" data-idx="${aIdx}">
                  <div class="row-title">${escapeHtml(alb.name)}</div>
                  <div class="row-sub">${escapeHtml(alb.artist ? `${alb.artist} · ${alb.trackIds.length} тр.` : `${alb.trackIds.length} тр.`)}</div>
                </div>
                <div class="row-tools">
                  <button class="play-uni-btn" data-action="play-pl-album-quick" data-idx="${aIdx}" aria-label="Играть">${SVG_PLAY_UNI}</button>
                </div>
              </div>
            `;
          }).join('')}</div>`
        : '';

      const offset = albums.reduce((sum, a) => sum + a.trackIds.length, 0);
      const looseHtml = looseIds.length
        ? `${albums.length ? `<div class="sub-heading">Треки (${looseIds.length})</div>` : ''}<div class="list">${looseIds.map((id, i) => buildTrackRow(st.tracks[id], offset + i, curId, 'play-pl-track')).join('')}</div>`
        : '';

      return `${albHtml}${looseHtml}`;
    }

    const ids = getSortedPlaylistIds(pl, st);
    if (!ids.length) {
      return `<div class="empty-note">${hasQuery ? 'Ничего не найдено' : ''}</div>`;
    }
    return `<div class="list">${ids.map((id, idx) => buildTrackRow(st.tracks[id], idx, curId, 'play-pl-track')).join('')}</div>`;
  }

  function renderPlaylistHtml(st) {
    const pl = Shard.Store.getPlaylist(ui.openPlaylist);
    if (!pl) {
      ui.openPlaylist = null;
      return renderHomeHtml(st);
    }
    const sortVal = st.settings.playlistSort || 'added';
    const sortRev = Boolean(st.settings.playlistSortRev);
    const hasQuery = Boolean(ui.plQuery.trim());
    const asCross = ui.plSearchMode && hasQuery;

    const menuItemsHtml = SORT_OPTIONS.map(([val, label]) =>
      `<button type="button" class="sort-dropdown-item ${val === sortVal ? 'is-selected' : ''}" data-action="pick-pl-sort" data-val="${val}"><span>${label}</span></button>`
    ).join('');

    return `
      <div class="section-bar">
        <span class="section-title">${escapeHtml(pl.name)}</span>
        <button class="play-uni-btn" data-action="play-pl-current" aria-label="Играть">${SVG_PLAY_UNI}</button>
      </div>
      <form class="search-row" id="form-pl-search">
        <div class="searchbox">
          <input id="input-pl-search" type="search" placeholder="Поиск..." value="${escapeHtml(ui.plQuery)}" autocomplete="off">
          ${searchActionBtnHtml('btn-pl-search-act', hasQuery, asCross)}
        </div>
      </form>
      <div class="sort-row">
        <div class="sort-dropdown ${ui.sortMenuOpen ? 'is-open' : ''}" id="pl-sort-dropdown">
          <button type="button" class="sort-dropdown-btn" id="btn-sort-dropdown" data-action="toggle-sort-menu">
            <span class="sort-dropdown-label" id="sort-dropdown-label">${escapeHtml(getSortLabel(sortVal))}</span>
            ${SVG_CHEVRON}
          </button>
          <div class="sort-dropdown-menu ${ui.sortMenuOpen ? 'is-open' : ''}" id="sort-dropdown-menu">
            ${menuItemsHtml}
          </div>
        </div>
        <button type="button" id="btn-sort-rev" class="sort-rev-btn ${sortRev ? 'is-active' : ''}" data-action="toggle-sort-rev" aria-label="Обратная сортировка">
          ${SVG_SORT_REV}
        </button>
      </div>
      <div id="pl-track-list" class="search-body">${buildPlaylistContentHtml(pl, st)}</div>
    `;
  }

  function updateSortControlsUi(st) {
    const sortVal = st.settings.playlistSort || 'added';
    const sortRev = Boolean(st.settings.playlistSortRev);
    const dd = $('pl-sort-dropdown');
    const menu = $('sort-dropdown-menu');
    const lbl = $('sort-dropdown-label');
    const revBtn = $('btn-sort-rev');
    if (dd) dd.classList.toggle('is-open', ui.sortMenuOpen);
    if (menu) {
      menu.classList.remove('is-dragging');
      menu.style.transform = '';
      menu.style.opacity = '';
      menu.classList.toggle('is-open', ui.sortMenuOpen);
      menu.querySelectorAll('.sort-dropdown-item').forEach((btn) => {
        btn.classList.toggle('is-selected', btn.dataset.val === sortVal);
      });
    }
    if (lbl) lbl.textContent = getSortLabel(sortVal);
    if (revBtn) revBtn.classList.toggle('is-active', sortRev);
    syncCanGoBack();
  }

  // --- ЭКРАН ЛОКАЛЬНОГО АЛЬБОМА ---
  function resolveOpenLocalAlbum(st) {
    if (!ui.openLocalAlbum) return null;
    if (typeof ui.openLocalAlbum === 'object' && Array.isArray(ui.openLocalAlbum.trackIds)) {
      const validIds = ui.openLocalAlbum.trackIds.filter((id) => Boolean(st.tracks[id]));
      if (!validIds.length) return null;
      return { name: ui.openLocalAlbum.name, trackIds: validIds };
    }
    return Shard.Store.getLocalAlbum(String(ui.openLocalAlbum));
  }

  function renderLocalAlbumHtml(st) {
    const alb = resolveOpenLocalAlbum(st);
    if (!alb) {
      ui.openLocalAlbum = null;
      if (ui.openPlaylist) return renderPlaylistHtml(st);
      return renderHomeHtml(st);
    }
    const curId = st.playback.currentTrackId;
    const listHtml = `<div class="list">${alb.trackIds.map((id, idx) => buildTrackRow(st.tracks[id], idx, curId, 'play-local-alb-track')).join('')}</div>`;
    return `
      <div class="section-bar">
        <span class="section-title">${escapeHtml(alb.name)}</span>
        <button class="play-uni-btn" data-action="play-local-alb-all" aria-label="Играть">${SVG_PLAY_UNI}</button>
      </div>
      ${listHtml}
    `;
  }

  function updatePlaylistListOnly(animate = false) {
    const st = Shard.Store.getState();
    const pl = Shard.Store.getPlaylist(ui.openPlaylist);
    if (!pl) return;
    const container = $('pl-track-list');
    if (!container) return;
    container.innerHTML = buildPlaylistContentHtml(pl, st);
    if (animate) pulseClass(container, 'anim-swap', 300);
  }

  function updatePlSearchBtn() {
    const btn = $('btn-pl-search-act');
    if (!btn) return;
    const has = Boolean(ui.plQuery.trim());
    const isClear = ui.plSearchMode && has;
    btn.classList.toggle('visible', has);
    btn.classList.toggle('is-clear', isClear);
    btn.setAttribute('aria-label', isClear ? 'Очистить' : 'Найти');
  }

  // --- ЭКРАН ПОИСКА (YTM / YT / ЛОК + ПЛАВНЫЕ ВКЛАДКИ ТРЕКИ / АЛЬБОМЫ / АВТОРЫ) ---
  function dlButtonHtml(remoteId, actionAttr) {
    const status = Shard.Net.isQueuedOrSaved(remoteId);
    if (status === 'saved') return '';
    if (status === 'queued') return `<button class="dl-icon-btn" data-dl-rid="${escapeHtml(remoteId)}" disabled>${SVG_DOTS}</button>`;
    return `<button class="dl-icon-btn" data-dl-rid="${escapeHtml(remoteId)}" ${actionAttr} aria-label="Скачать">${SVG_DL_BOLD}</button>`;
  }

  function patchDownloadButtonsInPlace() {
    const pane = activePane();
    if (!pane) return;
    pane.querySelectorAll('.dl-icon-btn[data-dl-rid]').forEach((btn) => {
      const rid = btn.dataset.dlRid;
      const status = Shard.Net.isQueuedOrSaved(rid);
      if (status === 'saved') {
        btn.classList.add('is-done-fade');
        setTimeout(() => { if (btn.parentNode) btn.remove(); }, 260);
      } else if (status === 'queued' && !btn.disabled) {
        btn.disabled = true;
        btn.innerHTML = SVG_DOTS;
      }
    });
  }

  function getLocalSearchMatches(st) {
    const q = ui.searchQuery.trim().toLowerCase();
    if (!q) return { albums: [], playlists: [], trackIds: [] };

    const scoreText = (txt) => {
      if (!txt) return 999999;
      const idx = txt.toLowerCase().indexOf(q);
      return idx < 0 ? 999999 : idx;
    };

    const albums = (st.localAlbums || [])
      .map((a) => ({ alb: a, pos: scoreText(a.name) }))
      .filter((x) => x.pos < 999999)
      .sort((a, b) => a.pos - b.pos || a.alb.name.localeCompare(b.alb.name, 'ru'))
      .map((x) => x.alb);

    const playlists = (st.playlists || [])
      .map((p) => ({ pl: p, pos: scoreText(p.name) }))
      .filter((x) => x.pos < 999999)
      .sort((a, b) => a.pos - b.pos || a.pl.name.localeCompare(b.pl.name, 'ru'))
      .map((x) => x.pl);

    const scoredTracks = [];
    for (const id of st.trackOrder) {
      const t = st.tracks[id];
      if (!t) continue;
      const pTitle = scoreText(t.title);
      const pArtist = scoreText(t.artist);
      const pAlbum = scoreText(t.album);
      const pPl = scoreText(t.playlist);
      const bestPos = Math.min(pTitle, pArtist, pAlbum, pPl);
      if (bestPos < 999999) {
        const fieldRank = bestPos === pTitle ? 0 : (bestPos === pArtist ? 1 : (bestPos === pAlbum ? 2 : 3));
        scoredTracks.push({ id, bestPos, fieldRank, title: t.title });
      }
    }
    scoredTracks.sort((a, b) =>
      a.bestPos - b.bestPos
      || a.fieldRank - b.fieldRank
      || a.title.localeCompare(b.title, 'ru')
    );

    return { albums, playlists, trackIds: scoredTracks.map((x) => x.id) };
  }

  function buildLocalSearchBodyHtml(st) {
    const q = ui.searchQuery.trim();
    if (!q) return '';

    const ql = q.toLowerCase();
    const easterHtml = (ql === '2027' || ql === 'shard' || ql === 'новый год')
      ? `<div class="easter-foot">shard ${APP_VERSION} · ${isNewYearWeek() || ql === '2027' || ql === 'новый год' ? 'с наступающим 2027 ✦' : 'чистый звук, ничего лишнего'}</div>`
      : '';

    const { albums, playlists, trackIds } = getLocalSearchMatches(st);
    if (!albums.length && !playlists.length && !trackIds.length) {
      return easterHtml || `<div class="empty-note">Ничего не найдено</div>`;
    }
    const curId = st.playback.currentTrackId;

    const albHtml = albums.length
      ? `
        <div class="list">
          ${albums.map((alb) => {
            const cover = Shard.Bridge.coverUrlForTrack(alb.sampleTrack);
            return `
              <div class="track-row track-row--featured">
                <img class="row-cover row-cover--lg art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async" data-action="open-local-album" data-alb="${encodeURIComponent(alb.name)}">
                <div class="row-main" data-action="open-local-album" data-alb="${encodeURIComponent(alb.name)}">
                  <div class="row-title">${escapeHtml(alb.name)}</div>
                  <div class="row-sub">${escapeHtml(alb.artist ? `${alb.artist} · ${alb.trackIds.length} тр.` : `${alb.trackIds.length} тр.`)}</div>
                </div>
                <div class="row-tools">
                  <button class="play-uni-btn" data-action="play-local-alb-quick" data-alb="${encodeURIComponent(alb.name)}" aria-label="Играть">${SVG_PLAY_UNI}</button>
                </div>
              </div>
            `;
          }).join('')}
        </div>
      `
      : '';

    const plHtml = playlists.length
      ? `
        <div class="list">
          ${playlists.map((pl) => `
            <div class="track-row track-row--featured">
              <div class="row-main" data-action="open-pl-from-search" data-pl="${encodeURIComponent(pl.name)}">
                <div class="row-title">${escapeHtml(pl.name)}</div>
                <div class="row-sub">Плейлист · ${pl.trackIds.length} тр.</div>
              </div>
              <div class="row-tools">
                <button class="play-uni-btn" data-action="play-pl-order" data-pl="${encodeURIComponent(pl.name)}" aria-label="Играть">${SVG_PLAY_UNI}</button>
              </div>
            </div>
          `).join('')}
        </div>
      `
      : '';

    const trHtml = trackIds.length
      ? `<div class="list">${trackIds.map((id, idx) => buildTrackRow(st.tracks[id], idx, curId, 'play-local-search')).join('')}</div>`
      : '';

    return `${albHtml}${plHtml}${trHtml}${easterHtml}`;
  }

  function buildSearchBodyHtml(st, source) {
    if (source === 'local') {
      return `<div id="local-search-body">${buildLocalSearchBodyHtml(st)}</div>`;
    }
    if (ui.searchLoading) {
      return `<div class="empty-note">...</div>`;
    }
    if (ui.searchError && ui.searchResults.length === 0) {
      return `<div class="empty-note">${escapeHtml(ui.searchError)}</div>`;
    }
    if (ui.searchResults.length > 0) {
      const inlineErr = ui.searchError ? `<div class="inline-err">${escapeHtml(ui.searchError)}</div>` : '';
      const moreBtn = ui.searchNextPage
        ? `<button class="btn" data-action="search-more" ${ui.searchLoadingMore ? 'disabled' : ''}>${ui.searchLoadingMore ? '...' : 'Загрузить ещё'}</button>`
        : '';

      const itemsHtml = `<div class="list">` + ui.searchResults.map((item, idx) => {
        const cover = Shard.Bridge.coverUrlForThumb(item.thumb);
        if (item.kind === 'track') {
          const sub = formatTrackSub(item, true);
          const dlBtn = dlButtonHtml(item.remoteId, `data-action="dl-search-track" data-idx="${idx}"`);
          return `
            <div class="track-row ${isRemotePlaying(item.remoteId, st) ? 'is-playing' : ''}" data-remote-id="${escapeHtml(item.remoteId)}">
              <img class="row-cover art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async" data-action="play-remote-search" data-idx="${idx}">
              <div class="row-main" data-action="play-remote-search" data-idx="${idx}">
                <div class="row-title">${escapeHtml(item.title)}</div>
                <div class="row-sub">${escapeHtml(sub)}</div>
              </div>
              ${dlBtn ? `<div class="row-tools">${dlBtn}</div>` : ''}
            </div>
          `;
        }
        if (item.kind === 'album') {
          return `
            <div class="track-row">
              <img class="row-cover art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async" data-action="open-remote-album" data-source="search" data-idx="${idx}">
              <div class="row-main" data-action="open-remote-album" data-source="search" data-idx="${idx}">
                <div class="row-title">${escapeHtml(item.title)}</div>
                <div class="row-sub">${escapeHtml(item.artist)}${item.count ? ' · ' + item.count + ' тр.' : ''}</div>
              </div>
              <div class="row-tools"><button class="dl-icon-btn" data-action="dl-remote-album-quick" data-source="search" data-idx="${idx}" aria-label="Скачать">${SVG_DL_BOLD}</button></div>
            </div>
          `;
        }
        return `
          <div class="track-row" data-action="open-remote-artist" data-idx="${idx}">
            <img class="row-cover row-cover--round art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async">
            <div class="row-main">
              <div class="row-title">${escapeHtml(item.name)}</div>
              <div class="row-sub">Исполнитель</div>
            </div>
          </div>
        `;
      }).join('') + `</div>`;

      return `${itemsHtml}${inlineErr}${moreBtn}`;
    }
    if (ui.searchQuery && ui.searchMode) {
      return `<div class="empty-note">Ничего не найдено</div>`;
    }
    return '';
  }

  function renderRemoteAlbumHtml(st) {
    const alb = ui.remoteView.data;
    const notSavedCount = alb.tracks.filter((t) => !Shard.Net.isQueuedOrSaved(t.remoteId)).length;
    const dlAllBtn = notSavedCount > 0
      ? `<button class="dl-icon-btn" data-action="dl-current-album" aria-label="Скачать">${SVG_DL_BOLD}</button>`
      : '';
    const listHtml = alb.tracks.length
      ? alb.tracks.map((t, idx) => {
          const cover = Shard.Bridge.coverUrlForThumb(t.thumb || alb.thumb);
          const sub = formatTrackSub(t, true);
          const dlBtn = dlButtonHtml(t.remoteId, `data-action="dl-album-track" data-idx="${idx}"`);
          return `
            <div class="track-row ${isRemotePlaying(t.remoteId, st) ? 'is-playing' : ''}" data-remote-id="${escapeHtml(t.remoteId)}">
              <img class="row-cover art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async" data-action="play-remote-album" data-idx="${idx}">
              <div class="row-main" data-action="play-remote-album" data-idx="${idx}">
                <div class="row-title"><span class="row-num">${String(t.trackNumber || idx + 1).padStart(2, '0')}</span>${escapeHtml(t.title)}</div>
                <div class="row-sub">${escapeHtml(sub)}</div>
              </div>
              ${dlBtn ? `<div class="row-tools">${dlBtn}</div>` : ''}
            </div>
          `;
        }).join('')
      : `<div class="empty-note">Пусто</div>`;
    return `
      <div class="section-bar">
        <span class="section-title">${escapeHtml(alb.title)}</span>
        <div class="row-tools">
          <button class="play-uni-btn" data-action="play-remote-album-all" aria-label="Играть">${SVG_PLAY_UNI}</button>
          ${dlAllBtn}
        </div>
      </div>
      <div class="list">${listHtml}</div>
    `;
  }

  function renderRemoteArtistHtml(st) {
    const view = ui.remoteView;
    const art = view.data;
    const sel = view.selectedIds;
    const batchControls = view.selectMode
      ? `
        <div class="batch-bar">
          <button class="btn btn--sm" data-action="artist-select-all">Все</button>
          <button id="btn-artist-dl-selected" class="dl-icon-btn" data-action="artist-dl-selected" ${sel.size === 0 ? 'disabled' : ''} aria-label="Скачать">${SVG_DL_BOLD}</button>
          <button class="btn btn--sm" data-action="artist-toggle-select">Отмена</button>
        </div>
      `
      : '';
    const albumsHtml = art.albums.length
      ? art.albums.map((alb, idx) => {
          const cover = Shard.Bridge.coverUrlForThumb(alb.thumb);
          return `
            <div class="track-row">
              ${view.selectMode ? `<input class="row-check" type="checkbox" data-action="artist-check-alb" data-id="${escapeHtml(alb.id)}" ${sel.has(alb.id) ? 'checked' : ''}>` : ''}
              <img class="row-cover art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async" data-action="open-remote-album" data-source="artist" data-idx="${idx}">
              <div class="row-main" data-action="open-remote-album" data-source="artist" data-idx="${idx}">
                <div class="row-title">${escapeHtml(alb.title)}</div>
                <div class="row-sub">${alb.count ? `${alb.count} тр.` : 'Релиз'}</div>
              </div>
              ${view.selectMode ? '' : `<div class="row-tools"><button class="dl-icon-btn" data-action="dl-remote-album-quick" data-source="artist" data-idx="${idx}" aria-label="Скачать">${SVG_DL_BOLD}</button></div>`}
            </div>
          `;
        }).join('')
      : '';
    const moreAlbBtn = art.albumsNextToken
      ? `<button class="btn" data-action="artist-more-albums" ${view.loadingMoreAlbums ? 'disabled' : ''}>${view.loadingMoreAlbums ? '...' : 'Загрузить ещё'}</button>`
      : '';
    const tracksHtml = art.tracks.length
      ? art.tracks.map((t, idx) => {
          const cover = Shard.Bridge.coverUrlForThumb(t.thumb);
          const sub = formatTrackSub(t, true);
          const dlBtn = dlButtonHtml(t.remoteId, `data-action="dl-artist-track" data-idx="${idx}"`);
          return `
            <div class="track-row ${isRemotePlaying(t.remoteId, st) ? 'is-playing' : ''}" data-remote-id="${escapeHtml(t.remoteId)}">
              <img class="row-cover art-bw" src="${escapeHtml(cover)}" alt="" loading="lazy" decoding="async" data-action="play-remote-artist" data-idx="${idx}">
              <div class="row-main" data-action="play-remote-artist" data-idx="${idx}">
                <div class="row-title">${escapeHtml(t.title)}</div>
                <div class="row-sub">${escapeHtml(sub)}</div>
              </div>
              ${dlBtn ? `<div class="row-tools">${dlBtn}</div>` : ''}
            </div>
          `;
        }).join('')
      : '';

    const inlineErr = ui.searchError ? `<div class="inline-err">${escapeHtml(ui.searchError)}</div>` : '';

    return `
      <div class="section-bar">
        <span class="section-title">${escapeHtml(art.name)}</span>
        ${art.albums.length && !view.selectMode ? `<button class="btn btn--sm" data-action="artist-toggle-select">Выбрать</button>` : ''}
      </div>
      ${batchControls}
      ${albumsHtml ? `<div class="sub-heading">Альбомы (${art.albums.length})</div><div class="list">${albumsHtml}</div>${moreAlbBtn}` : ''}
      ${tracksHtml ? `<div class="sub-heading">Треки (${art.tracks.length})</div><div class="list">${tracksHtml}</div>` : ''}
      ${inlineErr}
    `;
  }

  function renderSearchHtml(st) {
    const source = st.settings.searchSource || 'ytm';
    if (source !== 'local' && ui.remoteView) {
      if (ui.remoteView.type === 'album') return renderRemoteAlbumHtml(st);
      if (ui.remoteView.type === 'artist') return renderRemoteArtistHtml(st);
    }
    const hasQuery = Boolean(ui.searchQuery.trim());
    const asCross = (source === 'local' || ui.searchMode) && hasQuery;
    const tabIdx = Math.max(0, SEARCH_TABS.indexOf(ui.searchTab));
    return `
      <form class="search-row" id="form-search">
        <div class="searchbox">
          <input id="input-search" type="search" placeholder="${escapeHtml(searchPlaceholderFor(source))}" value="${escapeHtml(ui.searchQuery)}" autocomplete="off">
          ${searchActionBtnHtml('btn-search-act', hasQuery, asCross)}
        </div>
        <button type="button" id="btn-source-toggle" class="source-toggle" data-action="toggle-source">
          ${SOURCE_LABEL[source] || 'ytm'}
        </button>
      </form>
      <div id="search-tabs" class="search-tabs ${source === 'local' ? 'is-collapsed' : ''}">
        <div id="search-tabs-pill" class="search-tabs-pill" style="transform:translate3d(${tabIdx * 100}%,0,0)"></div>
        ${SEARCH_TABS.map((tb) => `<button type="button" class="search-tab ${tb === ui.searchTab ? 'is-active' : ''}" data-action="pick-search-tab" data-tab="${tb}">${SEARCH_TAB_LABELS[tb]}</button>`).join('')}
      </div>
      <div id="search-body" class="search-body">${buildSearchBodyHtml(st, source)}</div>
    `;
  }

  function syncSearchTabsUi(offsetRatio = 0, swiping = false) {
    const tabsEl = $('search-tabs');
    const pill = $('search-tabs-pill');
    const source = Shard.Store.getState().settings.searchSource || 'ytm';
    if (tabsEl) {
      tabsEl.classList.toggle('is-collapsed', source === 'local');
      tabsEl.querySelectorAll('.search-tab').forEach((btn) => {
        btn.classList.toggle('is-active', btn.dataset.tab === ui.searchTab);
      });
    }
    if (pill) {
      const idx = Math.max(0, SEARCH_TABS.indexOf(ui.searchTab));
      pill.classList.toggle('is-swiping', swiping);
      pill.style.transform = `translate3d(${(idx + offsetRatio) * 100}%, 0, 0)`;
    }
  }

  function updateMainSearchBtn() {
    const btn = $('btn-search-act');
    if (!btn) return;
    const source = Shard.Store.getState().settings.searchSource || 'ytm';
    const has = Boolean(ui.searchQuery.trim());
    const isClear = (source === 'local' || ui.searchMode) && has;
    btn.classList.toggle('visible', has);
    btn.classList.toggle('is-clear', isClear);
    btn.setAttribute('aria-label', isClear ? 'Очистить' : 'Найти');
  }

  function computeCurrentViewSig(st) {
    if (ui.searchOpen) {
      const source = st.settings.searchSource || 'ytm';
      if (source !== 'local' && ui.remoteView) {
        if (ui.remoteView.type === 'album') {
          return `ra:${ui.remoteView.data.id}:${ui.remoteView.data.tracks.length}`;
        }
        return `rart:${ui.remoteView.data.id}:${ui.remoteView.data.albums.length}:${ui.remoteView.selectMode}:${ui.remoteView.selectedIds.size}:${ui.remoteView.loadingMoreAlbums}:${ui.searchError}`;
      }
      const resSig = ui.searchResults.map((x) => x.remoteId || x.id).join(',');
      return `s:${source}:${ui.searchTab}:${ui.searchQuery}:${ui.searchMode}:${ui.searchLoading}:${ui.searchLoadingMore}:${ui.searchError}:${ui.searchNextPage}:${resSig}`;
    }
    if (ui.openLocalAlbum) {
      const alb = resolveOpenLocalAlbum(st);
      return `la:${alb ? alb.name + ':' + alb.trackIds.join(',') : 'none'}`;
    }
    if (ui.openPlaylist) {
      const pl = Shard.Store.getPlaylist(ui.openPlaylist);
      return `pl:${ui.openPlaylist}:${st.settings.playlistSort}:${st.settings.playlistSortRev}:${ui.plQuery}:${pl ? pl.trackIds.join(',') : ''}`;
    }
    const plsSig = st.playlists.map((p) => `${p.name}:${p.trackIds.length}`).join('|');
    return `home:${ui.libraryError}:${plsSig}:${st.trackOrder.join(',')}`;
  }

  function renderHtmlForCurrentState(st) {
    if (ui.searchOpen) return renderSearchHtml(st);
    if (ui.openLocalAlbum) return renderLocalAlbumHtml(st);
    if (ui.openPlaylist) return renderPlaylistHtml(st);
    return renderHomeHtml(st);
  }

  // --- ДВУХПАНЕЛЬНЫЙ ПЕРЕХОД ЭКРАНОВ (БЕЗ ПУСТОТЫ, БЕЗ ПРУЖИН, ПЛАВНО В ОДИН КОНЕЦ) ---
  function renderView(transitionDir = null, opts = {}) {
    const st = Shard.Store.getState();
    syncTopbarSearchUi();

    // Обновление поиска на месте (если уже открыт экран поиска и нет навигации)
    if (!transitionDir && ui.searchOpen && !(st.settings.searchSource !== 'local' && ui.remoteView)) {
      const existingForm = $('form-search');
      const bodyWrap = $('search-body');
      if (existingForm && bodyWrap) {
        const source = st.settings.searchSource || 'ytm';
        const inp = $('input-search');
        const toggleBtn = $('btn-source-toggle');
        if (inp) {
          inp.placeholder = searchPlaceholderFor(source);
          if (inp.value !== ui.searchQuery && document.activeElement !== inp) {
            inp.value = ui.searchQuery;
          }
        }
        if (toggleBtn) toggleBtn.textContent = SOURCE_LABEL[source] || 'ytm';
        updateMainSearchBtn();
        syncSearchTabsUi(0, false);
        const newBodyHtml = buildSearchBodyHtml(st, source);
        if (bodyWrap.innerHTML !== newBodyHtml) {
          bodyWrap.innerHTML = newBodyHtml;
          if (opts.animateBody) triggerSearchSlide(opts.animateBody);
        }
        ui.lastRenderedViewSig = computeCurrentViewSig(st);
        return;
      }
    }

    const sig = computeCurrentViewSig(st);

    if (!transitionDir) {
      const pane = activePane();
      if (sig === ui.lastRenderedViewSig && pane.innerHTML !== '') {
        updatePlayingHighlight();
        return;
      }
      ui.lastRenderedViewSig = sig;
      const prevScroll = pane.scrollTop;
      pane.innerHTML = renderHtmlForCurrentState(st);
      pane.scrollTop = prevScroll;
      return;
    }

    // Полный направленный двухпанельный переход
    if (ui.viewCleanupTimer) {
      clearTimeout(ui.viewCleanupTimer);
      ui.viewCleanupTimer = null;
    }

    const outgoing = activePane();
    const incoming = inactivePane();
    ui.activePaneIdx = 1 - ui.activePaneIdx;

    // Убираем id со старой панели, чтобы getElementById всегда бил в новую
    outgoing.querySelectorAll('[id]').forEach((el) => el.removeAttribute('id'));

    ui.lastRenderedViewSig = sig;
    incoming.innerHTML = renderHtmlForCurrentState(st);
    incoming.scrollTop = Number.isFinite(opts.scrollTop) ? opts.scrollTop : 0;

    // Сбрасываем старые классы и стили
    [outgoing, incoming].forEach((p) => {
      p.classList.remove('is-active', 'is-leaving', 'is-leaving-front', 'is-animating', 'is-edge-folding');
      p.style.transform = '';
      p.style.opacity = '';
      p.style.borderRadius = '';
    });

    outgoing.classList.add('is-leaving');
    outgoing.setAttribute('aria-hidden', 'true');
    incoming.classList.add('is-active');
    incoming.setAttribute('aria-hidden', 'false');

    // Начальные позы (без пружин, чистое скольжение)
    if (transitionDir === 'push') {
      incoming.style.transform = 'translate3d(34%, 0, 0)';
      incoming.style.opacity = '0';
      outgoing.style.transform = 'translate3d(0, 0, 0)';
      outgoing.style.opacity = '1';
    } else if (transitionDir === 'pop') {
      outgoing.classList.add('is-leaving-front');
      incoming.style.transform = 'translate3d(-18%, 0, 0)';
      incoming.style.opacity = '0.35';
      outgoing.style.transform = 'translate3d(0, 0, 0)';
      outgoing.style.opacity = '1';
    } else if (transitionDir === 'from-top') {
      incoming.style.transform = 'translate3d(0, -18px, 0)';
      incoming.style.opacity = '0';
      outgoing.style.transform = 'scale(1)';
      outgoing.style.opacity = '1';
    } else if (transitionDir === 'to-top') {
      outgoing.classList.add('is-leaving-front');
      incoming.style.transform = 'scale(0.98)';
      incoming.style.opacity = '0.4';
      outgoing.style.transform = 'translate3d(0, 0, 0)';
      outgoing.style.opacity = '1';
    }

    void incoming.offsetWidth;

    outgoing.classList.add('is-animating');
    incoming.classList.add('is-animating');

    incoming.style.transform = 'translate3d(0, 0, 0)';
    incoming.style.opacity = '1';

    if (transitionDir === 'push') {
      outgoing.style.transform = 'translate3d(-18%, 0, 0)';
      outgoing.style.opacity = '0';
    } else if (transitionDir === 'pop') {
      outgoing.style.transform = 'translate3d(36%, 0, 0)';
      outgoing.style.opacity = '0';
    } else if (transitionDir === 'from-top') {
      outgoing.style.transform = 'scale(0.98)';
      outgoing.style.opacity = '0';
    } else if (transitionDir === 'to-top') {
      outgoing.style.transform = 'translate3d(0, -18px, 0)';
      outgoing.style.opacity = '0';
    }

    ui.viewCleanupTimer = setTimeout(() => {
      ui.viewCleanupTimer = null;
      outgoing.classList.remove('is-leaving', 'is-leaving-front', 'is-animating');
      outgoing.style.transform = '';
      outgoing.style.opacity = '';
      outgoing.innerHTML = '';
      incoming.classList.remove('is-animating');
      incoming.style.transform = '';
      incoming.style.opacity = '';
    }, 360);
  }

  // --- СЕТЕВЫЕ ЗАПРОСЫ И СКАН БАЗЫ + СИНК ОЧЕРЕДИ ---
  async function refreshLibrary(silent = false, forceQueueSync = false) {
    const hadTracks = Shard.Store.getState().trackOrder.length > 0;
    if (!silent && !hadTracks) {
      ui.libraryError = '';
    }
    try {
      const data = await Shard.Bridge.scanShardFolder();
      ui.libraryError = '';
      const changed = Shard.Store.setLibrary(data.playlists, data.tracks);
      if (changed || !ui.didInitialLibrarySync || forceQueueSync || data.tracks.length === 0) {
        ui.didInitialLibrarySync = true;
        Shard.Bridge.syncNativeLibrary(Shard.Store.getState());
      }
    } catch (err) {
      if (!silent && !hadTracks) {
        ui.libraryError = err && err.message ? err.message : 'Ошибка чтения папки Music/shard';
        renderView();
      }
    } finally {
      renderDockMeta();
    }
  }

  async function runSearch(force = false, slideAnim = 'swap') {
    const st = Shard.Store.getState();
    const source = st.settings.searchSource || 'ytm';
    const q = ui.searchQuery.trim();
    if (!q) {
      ui.searchResults = [];
      ui.searchNextPage = null;
      ui.searchError = '';
      ui.searchLoading = false;
      renderView();
      return;
    }

    if (handleEasterCommand(q)) {
      return;
    }

    launchSearchArrow();

    if (source === 'local') {
      ui.searchMode = true;
      ui.searchLoading = false;
      renderView(null, { animateBody: slideAnim });
      return;
    }

    const reqId = ++ui.searchReqId;
    ui.searchMode = true;
    ui.remoteView = null;
    ui.searchError = '';

    if (!force) {
      const cached = Shard.Net.getCachedSearch(q, ui.searchTab, source);
      if (cached) {
        ui.searchResults = cached.items;
        ui.searchNextPage = cached.nextpage;
        ui.searchLoading = false;
        ui.searchLoadingMore = false;
        renderView(null, { animateBody: slideAnim });
        return;
      }
    }

    ui.searchLoading = true;
    ui.searchLoadingMore = false;
    ui.searchNextPage = null;
    renderView(null, { animateBody: slideAnim });

    try {
      const res = await Shard.Net.search(q, ui.searchTab, source, force);
      if (reqId !== ui.searchReqId) return;
      ui.searchResults = res.items || [];
      ui.searchNextPage = res.nextpage || null;
    } catch (err) {
      if (reqId !== ui.searchReqId) return;
      ui.searchResults = [];
      ui.searchError = err.message || 'Ошибка сети';
    } finally {
      if (reqId === ui.searchReqId) {
        ui.searchLoading = false;
        renderView(null, { animateBody: 'swap' });
      }
    }
  }

  async function loadMoreSearch() {
    if (!ui.searchNextPage || ui.searchLoadingMore) return;
    const reqId = ui.searchReqId;
    const source = Shard.Store.getState().settings.searchSource || 'ytm';
    ui.searchLoadingMore = true;
    ui.searchError = '';
    renderView();
    try {
      const res = await Shard.Net.searchNextPage(ui.searchQuery.trim(), ui.searchTab, source, ui.searchNextPage);
      if (reqId !== ui.searchReqId) return;
      const seen = new Set(ui.searchResults.map((x) => x.remoteId || x.id));
      (res.items || []).forEach((it) => {
        const key = it.remoteId || it.id;
        if (!seen.has(key)) { seen.add(key); ui.searchResults.push(it); }
      });
      ui.searchNextPage = res.nextpage || null;
    } catch (err) {
      if (reqId === ui.searchReqId) ui.searchError = err.message || 'Ошибка подгрузки';
    } finally {
      if (reqId === ui.searchReqId) {
        ui.searchLoadingMore = false;
        renderView();
      }
    }
  }

  async function loadMoreArtistAlbums() {
    if (!ui.remoteView || ui.remoteView.type !== 'artist') return;
    const view = ui.remoteView;
    const art = view.data;
    if (!art || !art.albumsNextToken || view.loadingMoreAlbums) return;
    const reqId = ui.searchReqId;
    const prevScroll = activePane().scrollTop;
    view.loadingMoreAlbums = true;
    ui.searchError = '';
    renderView();
    activePane().scrollTop = prevScroll;
    try {
      const res = await Shard.Net.fetchArtistMoreAlbums(art.id, art.albumsNextToken);
      if (reqId !== ui.searchReqId || ui.remoteView !== view) return;
      const seen = new Set(art.albums.map((a) => a.id));
      (res.albums || []).forEach((a) => {
        if (a && a.id && !seen.has(a.id)) {
          seen.add(a.id);
          art.albums.push(a);
        }
      });
      art.albumsNextToken = res.nextToken || null;
    } catch (err) {
      if (reqId === ui.searchReqId) ui.searchError = err.message || 'Ошибка подгрузки';
    } finally {
      if (reqId === ui.searchReqId && ui.remoteView === view) {
        view.loadingMoreAlbums = false;
        const keepScroll = activePane().scrollTop;
        renderView();
        activePane().scrollTop = keepScroll;
      }
    }
  }

  async function openRemoteAlbum(albMeta, fromArtist = null) {
    const reqId = ++ui.searchReqId;
    const source = Shard.Store.getState().settings.searchSource || 'ytm';
    ui.searchLoading = true;
    ui.searchError = '';
    renderView();
    try {
      const data = await Shard.Net.fetchAlbum(albMeta.id, albMeta.title, albMeta.artist, albMeta.source || source);
      if (reqId !== ui.searchReqId) return;
      ui.remoteView = { type: 'album', data, fromArtist };
      ui.searchLoading = false;
      renderView('push');
    } catch (err) {
      if (reqId !== ui.searchReqId) return;
      ui.remoteView = fromArtist;
      ui.searchError = err.message || 'Не удалось открыть альбом';
      ui.searchLoading = false;
      renderView();
    }
  }

  async function openRemoteArtist(artMeta) {
    const reqId = ++ui.searchReqId;
    const source = Shard.Store.getState().settings.searchSource || 'ytm';
    ui.searchLoading = true;
    ui.searchError = '';
    renderView();
    try {
      const data = await Shard.Net.fetchArtist(artMeta.id, artMeta.name, artMeta.source || source);
      if (reqId !== ui.searchReqId) return;
      ui.remoteView = { type: 'artist', data, selectMode: false, selectedIds: new Set(), loadingMoreAlbums: false };
      ui.searchLoading = false;
      renderView('push');
    } catch (err) {
      if (reqId !== ui.searchReqId) return;
      ui.searchError = err.message || 'Не удалось открыть автора';
      ui.searchLoading = false;
      renderView();
    }
  }

  function switchSearchTabTo(nextTab) {
    const curIdx = SEARCH_TABS.indexOf(ui.searchTab);
    const nextIdx = SEARCH_TABS.indexOf(nextTab);
    if (nextIdx < 0 || nextIdx === curIdx) return false;
    const slideDir = nextIdx > curIdx ? 'left' : 'right';
    ui.searchTab = nextTab;
    ui.searchReqId++;
    ui.searchLoading = false;
    ui.searchError = '';
    Shard.Bridge.haptic(1);
    syncSearchTabsUi(0, false);
    if (ui.searchQuery.trim()) {
      runSearch(false, slideDir);
    } else {
      ui.searchResults = [];
      ui.searchNextPage = null;
      renderView(null, { animateBody: slideDir });
    }
    return true;
  }

  function switchSearchTabByDelta(delta) {
    const idx = SEARCH_TABS.indexOf(ui.searchTab);
    const nextIdx = idx + delta;
    if (nextIdx < 0 || nextIdx >= SEARCH_TABS.length) return false;
    return switchSearchTabTo(SEARCH_TABS[nextIdx]);
  }

  // --- НАТИВНЫЙ PREDICTIVE BACK (ANDROID 14+ ОТ КРАЯ ЭКРАНА, БЕЗ 32PX ЗОН) ---
  const nativeBack = {
    active: false,
    edge: 0,
    target: null,
    detentHit: false,
    cachedH: 360
  };

  function resolveBackTarget() {
    if (ui.dlSheetOpen) return { kind: 'sheet', el: dom.dlSheet, close: () => closeDlSheet(false) };
    if (ui.lyricsOpen) return { kind: 'sheet', el: dom.lyricsSheet, close: () => closeLyricsSheet(false) };
    if (ui.queueOpen) return { kind: 'sheet', el: dom.queueSheet, close: () => closeQueueSheet(false) };
    if (ui.sheetOpen) return { kind: 'sheet', el: dom.playerSheet, close: () => closePlayerSheet(false) };
    if (ui.sortMenuOpen) return {
      kind: 'sort',
      el: $('sort-dropdown-menu'),
      close: () => { ui.sortMenuOpen = false; updateSortControlsUi(Shard.Store.getState()); }
    };
    if (ui.inlineSearchOpen) return { kind: 'inline', el: dom.topbarSearchForm, close: () => closeInlineSearch(true) };
    if (ui.searchOpen && ui.remoteView) return {
      kind: 'view-side',
      el: activePane(),
      close: () => {
        ui.searchReqId++;
        ui.searchLoading = false;
        ui.remoteView = (ui.remoteView.type === 'album' && ui.remoteView.fromArtist)
          ? ui.remoteView.fromArtist : null;
        renderView('pop');
      }
    };
    if (ui.searchOpen) return {
      kind: 'view-top',
      el: activePane(),
      close: () => {
        const inp = $('input-search');
        if (inp) { parkCursorAtEnd(inp); inp.blur(); }
        ui.searchOpen = false;
        renderView('to-top', { scrollTop: ui.preSearchScroll || 0 });
      }
    };
    if (ui.openLocalAlbum) return {
      kind: 'view-side',
      el: activePane(),
      close: () => { ui.openLocalAlbum = null; renderView('pop'); }
    };
    if (ui.openPlaylist) return {
      kind: 'view-side',
      el: activePane(),
      close: () => {
        ui.openPlaylist = null;
        ui.plQuery = '';
        ui.plSearchMode = false;
        ui.sortMenuOpen = false;
        renderView('pop');
      }
    };
    return null;
  }

  function clearNativeBackStyles(t) {
    if (!t || !t.el) return;
    t.el.classList.remove('is-dragging', 'is-edge-folding');
    t.el.style.transform = '';
    t.el.style.opacity = '';
    t.el.style.borderRadius = '';
    setBackdropLive(0, false);
    dom.appStage.classList.remove('is-dragging');
  }

  global.onShardBackStart = (edge) => {
    const target = resolveBackTarget();
    if (!target) return;
    forceResetGestures();
    claimGesture('native-back', 'native');
    nativeBack.active = true;
    nativeBack.edge = edge ? 1 : 0;
    nativeBack.target = target;
    nativeBack.detentHit = false;
    nativeBack.cachedH = (target.el && target.el.offsetHeight) || 360;
  };

  global.onShardBackProgress = (p, edge) => {
    if (!nativeBack.active) global.onShardBackStart(edge);
    const t = nativeBack.target;
    if (!t || !t.el) return;
    const clamped = Math.max(0, Math.min(1, Number(p) || 0));
    const ep = Math.pow(clamped, 0.88);
    const dir = (edge ? 1 : 0) === 1 ? -1 : 1;

    if (!nativeBack.detentHit && clamped >= 0.30) {
      nativeBack.detentHit = true;
      Shard.Bridge.haptic(1);
    } else if (nativeBack.detentHit && clamped < 0.22) {
      nativeBack.detentHit = false;
    }

    if (t.kind === 'sheet') {
      t.el.classList.add('is-dragging');
      t.el.style.transform = `translate3d(${(dir * ep * 16).toFixed(1)}px, ${(ep * nativeBack.cachedH * 0.62).toFixed(1)}px, 0) scale(${(1 - ep * 0.05).toFixed(4)})`;
      t.el.style.opacity = String((1 - ep * 0.22).toFixed(3));
      const onlySheet = (t.el === dom.playerSheet && !ui.queueOpen && !ui.lyricsOpen && !ui.dlSheetOpen)
        || (t.el !== dom.playerSheet && !ui.sheetOpen);
      if (onlySheet) {
        setBackdropLive(1 - ep, true);
        setStageDepth(1 - ep, true);
      }
    } else if (t.kind === 'sort') {
      t.el.classList.add('is-dragging');
      t.el.style.transform = `translate3d(${(dir * ep * 8).toFixed(1)}px, ${(-ep * 10).toFixed(1)}px, 0) scaleY(${(1 - ep * 0.5).toFixed(3)})`;
      t.el.style.opacity = String((1 - ep * 0.85).toFixed(3));
    } else if (t.kind === 'inline') {
      t.el.classList.add('is-dragging');
      t.el.style.transform = `translate3d(${(ep * 18).toFixed(1)}px, 0, 0) scaleX(${Math.max(0.2, 1 - ep * 0.8).toFixed(3)})`;
      t.el.style.opacity = String((1 - ep * 0.85).toFixed(3));
    } else if (t.kind === 'view-top') {
      t.el.classList.add('is-edge-folding');
      t.el.style.transform = `translate3d(${(dir * ep * 36).toFixed(1)}px, ${(-ep * 28).toFixed(1)}px, 0) scale(${(1 - ep * 0.085).toFixed(4)})`;
      t.el.style.borderRadius = `${(ep * 18).toFixed(1)}px`;
      t.el.style.opacity = String((1 - ep * 0.36).toFixed(3));
    } else if (t.kind === 'view-side') {
      t.el.classList.add('is-edge-folding');
      t.el.style.transform = `translate3d(${(dir * ep * 68).toFixed(1)}px, ${(ep * 6).toFixed(1)}px, 0) scale(${(1 - ep * 0.075).toFixed(4)})`;
      t.el.style.borderRadius = `${(ep * 18).toFixed(1)}px`;
      t.el.style.opacity = String((1 - ep * 0.32).toFixed(3));
    }
  };

  global.onShardBackCancel = () => {
    if (!nativeBack.active) return;
    const t = nativeBack.target;
    nativeBack.active = false;
    nativeBack.target = null;
    clearNativeBackStyles(t);
    releaseGesture('native-back', false);
    syncSheetLayers();
  };

  global.onShardBackCommit = () => {
    if (!nativeBack.active) {
      global.handleAndroidBack();
      return;
    }
    const t = nativeBack.target;
    nativeBack.active = false;
    nativeBack.target = null;
    clearNativeBackStyles(t);
    releaseGesture('native-back', false);
    if (t && typeof t.close === 'function') t.close();
  };

  global.handleAndroidBack = () => {
    const t = resolveBackTarget();
    if (!t) return false;
    Shard.Bridge.haptic(1);
    t.close();
    return true;
  };

  // --- СВАЙП-ЖЕСТЫ С ЖЁСТКОЙ БЛОКИРОВКОЙ И ЖИВЫМ ВЫТЯГИВАНИЕМ ---
  function bindGestures() {
    // Глобальный учёт активных пальцев: из одного жеста нельзя перейти в другой без отрыва
    window.addEventListener('pointerdown', (e) => {
      gesture.activePointers.add(e.pointerId);
    }, true);
    const onGlobalPointerEnd = (e) => {
      gesture.activePointers.delete(e.pointerId);
      if (gesture.activePointers.size === 0) {
        gesture.mustLiftAll = false;
      }
    };
    window.addEventListener('pointerup', onGlobalPointerEnd, true);
    window.addEventListener('pointercancel', onGlobalPointerEnd, true);
    window.addEventListener('blur', forceResetGestures);

    // 1. Мини-плеер: тап -> плей/пауза, X -> трек, Y вверх -> живое вытягивание 30%-панели
    let mPid = null, mStartX = 0, mStartY = 0, mStartTime = 0, mAxis = null, mSheetH = 260, mLastDx = 0, mLastDy = 0;
    dom.miniPlayer.addEventListener('pointerdown', (e) => {
      if (e.target.closest('button')) return;
      if (!claimGesture('mini', e.pointerId)) return;
      mPid = e.pointerId;
      mAxis = null;
      mStartX = e.clientX;
      mStartY = e.clientY;
      mStartTime = Date.now();
      mLastDx = 0;
      mLastDy = 0;
      mSheetH = Math.max(200, (dom.playerSheet.offsetHeight || 280) - 72);
      try { dom.miniPlayer.setPointerCapture(e.pointerId); } catch (_) {}
    });

    dom.miniPlayer.addEventListener('pointermove', (e) => {
      if (!ownsGesture('mini', e.pointerId)) return;
      const dx = e.clientX - mStartX;
      const dy = e.clientY - mStartY;
      mLastDx = dx;
      mLastDy = dy;

      if (!mAxis) {
        if (Math.abs(dx) > 12 || Math.abs(dy) > 12) {
          if (Math.abs(dx) >= Math.abs(dy)) {
            mAxis = 'x';
            dom.miniInner.classList.add('is-dragging');
          } else if (dy < 0) {
            mAxis = 'y';
            dom.playerSheet.classList.add('is-dragging');
          } else {
            mAxis = 'ignore';
          }
        } else {
          return;
        }
      }

      if (mAxis === 'x') {
        const damped = Math.max(-72, Math.min(72, dx * 0.68));
        dom.miniInner.style.transform = `translate3d(${damped.toFixed(1)}px, 0, 0)`;
      } else if (mAxis === 'y') {
        const pull = Math.max(0, -dy);
        const yPos = Math.max(0, mSheetH - pull);
        const ratio = Math.min(1, pull / mSheetH);
        dom.playerSheet.style.transform = `translate3d(0, ${yPos.toFixed(1)}px, 0)`;
        setBackdropLive(ratio, true);
        setStageDepth(ratio * 0.72, true);
      }
    });

    const endMiniDrag = (e, cancelled) => {
      if (!ownsGesture('mini', e.pointerId)) return;
      const axis = mAxis;
      const dx = mLastDx;
      const dy = mLastDy;
      const dt = Math.max(1, Date.now() - mStartTime);
      mPid = null;
      mAxis = null;

      dom.miniInner.classList.remove('is-dragging');
      dom.miniInner.style.transform = '';
      dom.playerSheet.classList.remove('is-dragging');
      dom.playerSheet.style.transform = '';
      releaseGesture('mini', true);

      if (cancelled) {
        syncSheetLayers();
        return;
      }
      if (axis === 'x') {
        if (dx < -40 || (dx < -22 && (-dx / dt) > 0.35)) {
          ui.pendingTrackDir = 'next';
          Shard.Audio.next();
        } else if (dx > 40 || (dx > 22 && (dx / dt) > 0.35)) {
          ui.pendingTrackDir = 'prev';
          Shard.Audio.prev();
        }
      } else if (axis === 'y') {
        const pull = -dy;
        if (pull > mSheetH * 0.22 || (pull > 24 && (pull / dt) > 0.35)) {
          openPlayerSheet(true);
        } else {
          syncSheetLayers();
        }
      } else if (Math.hypot(dx, dy) < 26 && dt < 420) {
        Shard.Audio.togglePlay();
      }
    };
    dom.miniPlayer.addEventListener('pointerup', (e) => endMiniDrag(e, false));
    dom.miniPlayer.addEventListener('pointercancel', (e) => endMiniDrag(e, true));

    // 2. Волновая полоса прокрутки (кэшируем rect на pointerdown -> ноль дёрганий)
    let waveRect = null;
    const calcWaveRatio = (clientX) => {
      if (!waveRect || waveRect.width <= 0) return 0;
      return Math.max(0, Math.min(1, (clientX - waveRect.left) / waveRect.width));
    };

    dom.waveCapsule.addEventListener('pointerdown', (e) => {
      e.stopPropagation();
      if (!claimGesture('wave', e.pointerId)) return;
      waveRect = dom.waveTrack.getBoundingClientRect();
      ui.isSeeking = true;
      dom.waveCapsule.classList.add('is-seeking');
      ui.seekRatioPreview = calcWaveRatio(e.clientX);
      renderDockTime(Shard.Audio.getSnapshot());
      try { dom.waveCapsule.setPointerCapture(e.pointerId); } catch (_) {}
    });

    dom.waveCapsule.addEventListener('pointermove', (e) => {
      if (!ownsGesture('wave', e.pointerId) || !ui.isSeeking) return;
      e.stopPropagation();
      ui.seekRatioPreview = calcWaveRatio(e.clientX);
      renderDockTime(Shard.Audio.getSnapshot());
    });

    const endWaveSeek = (e, commit) => {
      if (!ownsGesture('wave', e.pointerId)) return;
      e.stopPropagation();
      ui.isSeeking = false;
      waveRect = null;
      dom.waveCapsule.classList.remove('is-seeking');
      releaseGesture('wave', true);
      if (commit) {
        Shard.Bridge.haptic(1);
        Shard.Audio.seekRatio(ui.seekRatioPreview);
      } else {
        renderDockTime(Shard.Audio.getSnapshot());
      }
    };
    dom.waveCapsule.addEventListener('pointerup', (e) => endWaveSeek(e, true));
    dom.waveCapsule.addEventListener('pointercancel', (e) => endWaveSeek(e, false));

    // 3. 30%-панель плеера: вниз -> закрыть, вверх -> живое вытягивание очереди, X по шапке -> трек
    let sStartX = 0, sStartY = 0, sStartTime = 0, sAxis = null, sOnTop = false;
    let sSheetH = 260, sQueueH = 440, sLastDx = 0, sLastDy = 0, sPullingQueue = false;

    dom.playerSheet.addEventListener('pointerdown', (e) => {
      if (e.target.closest('button') || e.target.closest('#wave-capsule')) return;
      if (!claimGesture('player-sheet', e.pointerId)) return;
      sAxis = null;
      sPullingQueue = false;
      sStartX = e.clientX;
      sStartY = e.clientY;
      sStartTime = Date.now();
      sLastDx = 0;
      sLastDy = 0;
      sOnTop = Boolean(e.target.closest('#sheet-top'));
      sSheetH = Math.max(200, (dom.playerSheet.offsetHeight || 280) - 72);
      sQueueH = Math.max(320, (dom.queueSheet.offsetHeight || 480) - 72);
      try { dom.playerSheet.setPointerCapture(e.pointerId); } catch (_) {}
    });

    dom.playerSheet.addEventListener('pointermove', (e) => {
      if (!ownsGesture('player-sheet', e.pointerId)) return;
      const dx = e.clientX - sStartX;
      const dy = e.clientY - sStartY;
      sLastDx = dx;
      sLastDy = dy;

      if (!sAxis) {
        if (Math.abs(dx) > 11 || Math.abs(dy) > 11) {
          if (sOnTop && Math.abs(dx) > Math.abs(dy)) {
            sAxis = 'x';
            dom.sheetTop.classList.add('is-dragging');
          } else if (dy > 0) {
            sAxis = 'y-down';
            dom.playerSheet.classList.add('is-dragging');
          } else {
            sAxis = 'y-up';
            sPullingQueue = true;
            renderQueueList();
            dom.queueSheet.classList.add('is-dragging');
            dom.playerSheet.classList.add('is-dragging');
          }
        } else {
          return;
        }
      }

      if (sAxis === 'y-down') {
        const clampedY = Math.max(0, dy);
        const ratio = Math.min(1, clampedY / sSheetH);
        dom.playerSheet.style.transform = `translate3d(0, ${clampedY.toFixed(1)}px, 0)`;
        setBackdropLive(1 - ratio, true);
        setStageDepth((1 - ratio) * 0.72, true);
      } else if (sAxis === 'y-up') {
        const pull = Math.max(0, -dy);
        const yPos = Math.max(0, sQueueH - pull * 1.25);
        const ratio = Math.min(1, (pull * 1.25) / sQueueH);
        dom.queueSheet.style.transform = `translate3d(0, ${yPos.toFixed(1)}px, 0)`;
        dom.playerSheet.style.transform = `scale(${(1 - ratio * 0.05).toFixed(4)})`;
        dom.playerSheet.style.opacity = String((1 - ratio * 0.45).toFixed(3));
        setStageDepth(0.72 + ratio * 0.28, true);
      } else if (sAxis === 'x') {
        const damped = Math.max(-72, Math.min(72, dx * 0.68));
        dom.sheetTop.style.transform = `translate3d(${damped.toFixed(1)}px, 0, 0)`;
      }
    });

    const endSheetDrag = (e, cancelled) => {
      if (!ownsGesture('player-sheet', e.pointerId)) return;
      const axis = sAxis;
      const dx = sLastDx;
      const dy = sLastDy;
      const dt = Math.max(1, Date.now() - sStartTime);
      sAxis = null;

      dom.playerSheet.classList.remove('is-dragging');
      dom.playerSheet.style.transform = '';
      dom.playerSheet.style.opacity = '';
      dom.sheetTop.classList.remove('is-dragging');
      dom.sheetTop.style.transform = '';
      if (sPullingQueue) {
        sPullingQueue = false;
        dom.queueSheet.classList.remove('is-dragging');
        dom.queueSheet.style.transform = '';
      }
      releaseGesture('player-sheet', true);

      if (cancelled) {
        syncSheetLayers();
        return;
      }
      if (axis === 'y-down') {
        if (dy > 48 || (dy > 24 && (dy / dt) > 0.4)) {
          closePlayerSheet(true);
        } else {
          syncSheetLayers();
        }
      } else if (axis === 'y-up') {
        const pull = -dy;
        if (pull > 42 || (pull > 22 && (pull / dt) > 0.35)) {
          openQueueSheet(true);
        } else {
          syncSheetLayers();
        }
      } else if (axis === 'x') {
        if (dx < -42 || (dx < -24 && (-dx / dt) > 0.35)) {
          ui.pendingTrackDir = 'next';
          Shard.Audio.next();
        } else if (dx > 42 || (dx > 24 && (dx / dt) > 0.35)) {
          ui.pendingTrackDir = 'prev';
          Shard.Audio.prev();
        }
      }
    };
    dom.playerSheet.addEventListener('pointerup', (e) => endSheetDrag(e, false));
    dom.playerSheet.addEventListener('pointercancel', (e) => endSheetDrag(e, true));

    // 4. Универсальный свайп вниз для закрытия шторок (шапка И тело, если скролл в нуле)
    const bindSheetDismiss = (ownerId, headEl, bodyEl, sheetEl, onClose) => {
      let hStartY = 0, hStartTime = 0, hSheetH = 400, hLastDy = 0;
      headEl.addEventListener('pointerdown', (e) => {
        if (e.target.closest('button')) return;
        if (!claimGesture(ownerId + '-head', e.pointerId)) return;
        hStartY = e.clientY;
        hStartTime = Date.now();
        hLastDy = 0;
        hSheetH = Math.max(220, (sheetEl.offsetHeight || 420) - 72);
        sheetEl.classList.add('is-dragging');
        try { headEl.setPointerCapture(e.pointerId); } catch (_) {}
      });
      headEl.addEventListener('pointermove', (e) => {
        if (!ownsGesture(ownerId + '-head', e.pointerId)) return;
        const dy = Math.max(0, e.clientY - hStartY);
        hLastDy = dy;
        sheetEl.style.transform = `translate3d(0, ${dy.toFixed(1)}px, 0)`;
        if (!ui.sheetOpen || sheetEl === dom.playerSheet) {
          const r = Math.min(1, dy / hSheetH);
          setBackdropLive(1 - r, true);
          setStageDepth(1 - r, true);
        }
      });
      const finishHead = (e, cancelled) => {
        if (!ownsGesture(ownerId + '-head', e.pointerId)) return;
        const dy = hLastDy;
        const dt = Math.max(1, Date.now() - hStartTime);
        sheetEl.classList.remove('is-dragging');
        sheetEl.style.transform = '';
        releaseGesture(ownerId + '-head', true);
        if (!cancelled && (dy > 52 || (dy > 24 && (dy / dt) > 0.42))) {
          onClose();
        } else {
          syncSheetLayers();
        }
      };
      headEl.addEventListener('pointerup', (e) => finishHead(e, false));
      headEl.addEventListener('pointercancel', (e) => finishHead(e, true));

      if (!bodyEl) return;
      let bStartX = 0, bStartY = 0, bStartTime = 0, bCanPull = false, bPulling = false, bLastDy = 0, bSheetH = 400;
      bodyEl.addEventListener('touchstart', (e) => {
        if (e.touches.length !== 1 || gesture.owner || gesture.mustLiftAll) {
          bCanPull = false;
          return;
        }
        const t = e.touches[0];
        bStartX = t.clientX;
        bStartY = t.clientY;
        bStartTime = Date.now();
        bCanPull = (bodyEl.scrollTop <= 1);
        bPulling = false;
        bLastDy = 0;
        bSheetH = Math.max(220, (sheetEl.offsetHeight || 420) - 72);
      }, { passive: true });

      bodyEl.addEventListener('touchmove', (e) => {
        if (!bCanPull || e.touches.length !== 1) return;
        const t = e.touches[0];
        const dx = t.clientX - bStartX;
        const dy = t.clientY - bStartY;
        if (!bPulling) {
          if (bodyEl.scrollTop > 1 || dy < -6 || (Math.abs(dx) > 12 && Math.abs(dx) > Math.abs(dy))) {
            bCanPull = false;
            return;
          }
          if (dy > 11 && Math.abs(dy) > Math.abs(dx) * 1.2) {
            if (!claimGesture(ownerId + '-body', 'touch')) {
              bCanPull = false;
              return;
            }
            bPulling = true;
            sheetEl.classList.add('is-dragging');
          } else {
            return;
          }
        }
        e.preventDefault();
        bLastDy = Math.max(0, dy);
        sheetEl.style.transform = `translate3d(0, ${bLastDy.toFixed(1)}px, 0)`;
        if (!ui.sheetOpen) {
          const r = Math.min(1, bLastDy / bSheetH);
          setBackdropLive(1 - r, true);
          setStageDepth(1 - r, true);
        }
      }, { passive: false });

      const finishBody = (cancelled) => {
        if (!bPulling) {
          bCanPull = false;
          return;
        }
        const dy = bLastDy;
        const dt = Math.max(1, Date.now() - bStartTime);
        bPulling = false;
        bCanPull = false;
        bLastDy = 0;
        sheetEl.classList.remove('is-dragging');
        sheetEl.style.transform = '';
        releaseGesture(ownerId + '-body', true);
        if (!cancelled && (dy > 56 || (dy > 26 && (dy / dt) > 0.45))) {
          onClose();
        } else {
          syncSheetLayers();
        }
      };
      bodyEl.addEventListener('touchend', () => finishBody(false), { passive: true });
      bodyEl.addEventListener('touchcancel', () => finishBody(true), { passive: true });
    };

    bindSheetDismiss('queue', dom.queueHead, dom.queueList, dom.queueSheet, () => closeQueueSheet(true));
    bindSheetDismiss('lyrics', dom.lyricsHead, dom.lyricsBody, dom.lyricsSheet, () => closeLyricsSheet(true));
    bindSheetDismiss('dl', dom.dlSheetHead, dom.dlSheetList, dom.dlSheet, () => closeDlSheet(true));

    // 5. Плашка загрузки: тап или живой свайп вверх -> раскрыть 30%-шторку загрузок
    let dlStartX = 0, dlStartY = 0, dlStartTime = 0, dlDragging = false, dlSheetH = 260, dlLastDy = 0;
    dom.dlBar.addEventListener('pointerdown', (e) => {
      if (!claimGesture('dlbar', e.pointerId)) return;
      dlStartX = e.clientX;
      dlStartY = e.clientY;
      dlStartTime = Date.now();
      dlDragging = false;
      dlLastDy = 0;
      dlSheetH = Math.max(200, (dom.dlSheet.offsetHeight || 280) - 72);
      try { dom.dlBar.setPointerCapture(e.pointerId); } catch (_) {}
    });
    dom.dlBar.addEventListener('pointermove', (e) => {
      if (!ownsGesture('dlbar', e.pointerId)) return;
      const dy = e.clientY - dlStartY;
      dlLastDy = dy;
      if (!dlDragging && dy < -10) {
        dlDragging = true;
        renderDlSheet();
        dom.dlSheet.classList.add('is-dragging');
      }
      if (dlDragging) {
        const pull = Math.max(0, -dy);
        const yPos = Math.max(0, dlSheetH - pull);
        dom.dlSheet.style.transform = `translate3d(0, ${yPos.toFixed(1)}px, 0)`;
      }
    });
    const endDlBar = (e, cancelled) => {
      if (!ownsGesture('dlbar', e.pointerId)) return;
      const dx = e.clientX - dlStartX;
      const dy = dlLastDy;
      const dt = Math.max(1, Date.now() - dlStartTime);
      const wasDrag = dlDragging;
      dlDragging = false;
      dom.dlSheet.classList.remove('is-dragging');
      dom.dlSheet.style.transform = '';
      releaseGesture('dlbar', true);
      if (cancelled) {
        syncSheetLayers();
        return;
      }
      if (wasDrag) {
        if (-dy > 38 || (-dy > 18 && (-dy / dt) > 0.35)) openDlSheet(true);
        else syncSheetLayers();
      } else if (Math.hypot(dx, dy) < 28 && dt < 420) {
        openDlSheet(true);
      }
    };
    dom.dlBar.addEventListener('pointerup', (e) => endDlBar(e, false));
    dom.dlBar.addEventListener('pointercancel', (e) => endDlBar(e, true));

    // 6. Горизонтальный свайп в онлайн-поиске: Треки <-> Альбомы <-> Авторы (с живой пилюлей!)
    let swStartX = 0, swStartY = 0, swStartTime = 0, swActive = false, swLocked = false, swLastDx = 0, swWidth = 360;
    dom.viewStage.addEventListener('touchstart', (e) => {
      swActive = false;
      swLocked = false;
      swLastDx = 0;
      if (gesture.owner || gesture.mustLiftAll) return;
      if (!ui.searchOpen || ui.remoteView) return;
      const source = Shard.Store.getState().settings.searchSource || 'ytm';
      if (source === 'local') return;
      if (e.touches.length !== 1) return;
      if (e.target.closest('input') || e.target.closest('.search-row') || e.target.closest('.search-tabs')) return;
      swStartX = e.touches[0].clientX;
      swStartY = e.touches[0].clientY;
      swStartTime = Date.now();
      swWidth = Math.max(240, dom.viewStage.offsetWidth || 360);
      swActive = true;
    }, { passive: true });

    dom.viewStage.addEventListener('touchmove', (e) => {
      if (!swActive || e.touches.length !== 1) return;
      const dx = e.touches[0].clientX - swStartX;
      const dy = e.touches[0].clientY - swStartY;
      const idx = SEARCH_TABS.indexOf(ui.searchTab);
      const canGoPrev = idx > 0;
      const canGoNext = idx < SEARCH_TABS.length - 1;

      if (!swLocked) {
        if (Math.abs(dy) > 10 && Math.abs(dy) >= Math.abs(dx)) {
          swActive = false;
          return;
        }
        if (Math.abs(dx) > 12 && Math.abs(dx) > Math.abs(dy) * 1.2) {
          if (!claimGesture('search-swipe', 'touch')) {
            swActive = false;
            return;
          }
          swLocked = true;
          const body = $('search-body');
          if (body) body.classList.add('is-swiping');
        } else {
          return;
        }
      }

      e.preventDefault();
      let effDx = dx;
      if ((!canGoPrev && dx > 0) || (!canGoNext && dx < 0)) {
        effDx = dx * 0.18; // мягкое сопротивление на краю, без перескока
      }
      swLastDx = effDx;

      const body = $('search-body');
      if (body) {
        const offset = Math.max(-96, Math.min(96, effDx * 0.52));
        body.style.transform = `translate3d(${offset.toFixed(1)}px, 0, 0)`;
        body.style.opacity = String((1 - Math.min(0.28, Math.abs(offset) / 260)).toFixed(3));
      }
      const pillDelta = Math.max(-0.95, Math.min(0.95, -effDx / (swWidth * 0.78)));
      syncSearchTabsUi(pillDelta, true);
    }, { passive: false });

    const endSearchSwipe = (cancelled) => {
      if (!swActive) return;
      const wasLocked = swLocked;
      const dx = swLastDx;
      const dt = Math.max(1, Date.now() - swStartTime);
      swActive = false;
      swLocked = false;
      swLastDx = 0;
      const body = $('search-body');
      if (body) {
        body.classList.remove('is-swiping');
        body.style.transform = '';
        body.style.opacity = '';
      }
      if (wasLocked) {
        releaseGesture('search-swipe', true);
        ui.blockViewClickUntil = Date.now() + 260;
      }
      if (cancelled || !wasLocked) {
        syncSearchTabsUi(0, false);
        return;
      }
      const fastSwipe = Math.abs(dx) > 22 && (Math.abs(dx) / dt) > 0.35;
      let switched = false;
      if (dx < -44 || (fastSwipe && dx < -18)) switched = switchSearchTabByDelta(1);
      else if (dx > 44 || (fastSwipe && dx > 18)) switched = switchSearchTabByDelta(-1);
      if (!switched) syncSearchTabsUi(0, false);
    };
    dom.viewStage.addEventListener('touchend', () => endSearchSwipe(false), { passive: true });
    dom.viewStage.addEventListener('touchcancel', () => endSearchSwipe(true), { passive: true });
  }

  global.onShardAppResume = () => {
    Shard.Audio.syncFromNative(false);
    Shard.Net.syncFromNative();
    renderDownloadBar();
    renderDockMeta();
    renderDockTime(Shard.Audio.getSnapshot());
    updatePlayingHighlight();
    // Тихо проверяем базу и очередь (если ничего не менялось — экран вообще не моргнёт)
    refreshLibrary(true, false);
  };

  // --- СОБЫТИЯ ---
  function bindEvents() {
    document.addEventListener('visibilitychange', () => {
      if (!document.hidden && ui.snowEnabled && !snow.raf) {
        snow.lastTs = performance.now();
        snow.raf = requestAnimationFrame(snowLoop);
      }
      syncWavePulseLoop();
    });
    window.addEventListener('resize', () => {
      if (ui.snowEnabled) resizeSnow();
    });

    // Надпись shard: тап -> тихое обновление базы + очереди; 5 тапов -> пасхалка версии; удержание 0.9с -> плавная инверсия темы
    let brandHoldTimer = null;
    let brandHoldFired = false;
    let brandSx = 0, brandSy = 0;

    const clearBrandHold = () => {
      dom.brandRefresh.classList.remove('is-charging');
      if (brandHoldTimer) {
        clearTimeout(brandHoldTimer);
        brandHoldTimer = null;
      }
    };

    dom.brandRefresh.addEventListener('pointerdown', (e) => {
      clearBrandHold();
      brandHoldFired = false;
      brandSx = e.clientX;
      brandSy = e.clientY;
      dom.brandRefresh.classList.add('is-charging');
      try { dom.brandRefresh.setPointerCapture(e.pointerId); } catch (_) {}
      brandHoldTimer = setTimeout(() => {
        brandHoldTimer = null;
        brandHoldFired = true;
        dom.brandRefresh.classList.remove('is-charging');
        toggleInvertedTheme();
      }, 900);
    });
    dom.brandRefresh.addEventListener('pointermove', (e) => {
      if (!brandHoldTimer) return;
      if (Math.hypot(e.clientX - brandSx, e.clientY - brandSy) > 28) clearBrandHold();
    });
    dom.brandRefresh.addEventListener('pointerup', clearBrandHold);
    dom.brandRefresh.addEventListener('pointercancel', clearBrandHold);

    dom.brandRefresh.addEventListener('click', () => {
      if (brandHoldFired) {
        brandHoldFired = false;
        return;
      }
      // 5 быстрых тапов -> пасхалка
      ui.brandTapCount++;
      clearTimeout(ui.brandTapTimer);
      ui.brandTapTimer = setTimeout(() => { ui.brandTapCount = 0; }, 900);
      if (ui.brandTapCount >= 5) {
        ui.brandTapCount = 0;
        Shard.Bridge.haptic(2);
        const count = Shard.Store.getState().trackOrder.length;
        const msg = isNewYearPeak()
          ? `${APP_VERSION} · с новым годом ✦`
          : (isNewYearWeek()
            ? `${APP_VERSION} · с наступающим ✦`
            : `shard ${APP_VERSION} · ${count} тр.`);
        showBrandEasterMessage(msg, 2800);
        return;
      }
      pulseClass(dom.brandRefresh, 'is-refreshing', 320);
      refreshLibrary(true, true);
    });

    // Долгое удержание (1.1с) на обложке в 30%-панели -> пасхалка «Живая волна»
    let coverHoldTimer = null;
    let coverSx = 0, coverSy = 0;
    const clearCoverHold = () => {
      if (coverHoldTimer) {
        clearTimeout(coverHoldTimer);
        coverHoldTimer = null;
      }
    };
    dom.sheetCover.addEventListener('pointerdown', (e) => {
      clearCoverHold();
      coverSx = e.clientX;
      coverSy = e.clientY;
      coverHoldTimer = setTimeout(() => {
        coverHoldTimer = null;
        ui.wavePulseMode = !ui.wavePulseMode;
        Shard.Bridge.haptic(2);
        syncWavePulseLoop();
      }, 1100);
    });
    dom.sheetCover.addEventListener('pointermove', (e) => {
      if (!coverHoldTimer) return;
      if (Math.hypot(e.clientX - coverSx, e.clientY - coverSy) > 16) clearCoverHold();
    });
    dom.sheetCover.addEventListener('pointerup', clearCoverHold);
    dom.sheetCover.addEventListener('pointercancel', clearCoverHold);

    // Кнопка лупы в шапке
    dom.btnSearch.addEventListener('click', () => {
      if (ui.inlineSearchOpen) {
        closeInlineSearch(true);
        return;
      }
      if (ui.searchOpen) {
        const inp = $('input-search');
        if (inp) {
          parkCursorAtEnd(inp);
          inp.blur();
        }
        ui.searchOpen = false;
        renderView('to-top', { scrollTop: ui.preSearchScroll || 0 });
        return;
      }
      if (!hasExistingSearch()) {
        openInlineSearch();
        return;
      }
      ui.preSearchScroll = activePane() ? activePane().scrollTop : 0;
      ui.searchOpen = true;
      ui.sortMenuOpen = false;
      renderView('from-top');
      if (!ui.remoteView) {
        focusInputAtEnd($('input-search'));
      }
    });

    dom.inputTopbarSearch.addEventListener('input', () => {
      ui.searchQuery = dom.inputTopbarSearch.value;
    });

    dom.topbarSearchForm.addEventListener('submit', (e) => {
      e.preventDefault();
      const q = dom.inputTopbarSearch.value.trim();
      if (!q) return;
      if (handleEasterCommand(q)) {
        ui.searchQuery = '';
        dom.inputTopbarSearch.value = '';
        closeInlineSearch(true);
        return;
      }
      const fromRect = dom.topbarSearchForm.getBoundingClientRect();
      ui.searchQuery = q;
      parkCursorAtEnd(dom.inputTopbarSearch);
      dom.inputTopbarSearch.blur();
      ui.preSearchScroll = activePane() ? activePane().scrollTop : 0;
      ui.inlineSearchOpen = false;
      ui.searchOpen = true;
      ui.sortMenuOpen = false;
      renderView('from-top');
      flipSearchFromRect(fromRect);
      runSearch(false, 'swap');
    });

    dom.btnTopbarSource.addEventListener('click', (e) => {
      e.preventDefault();
      e.stopPropagation();
      const cur = Shard.Store.getState().settings.searchSource || 'ytm';
      const next = SOURCE_ORDER[(SOURCE_ORDER.indexOf(cur) + 1) % SOURCE_ORDER.length];
      Shard.Store.setSetting('searchSource', next);
      syncTopbarSearchUi();
      pulseClass(dom.btnTopbarSource, 'is-flipping', 220);
      focusInputAtEnd(dom.inputTopbarSearch);
    });

    dom.btnDlToggle.addEventListener('click', () => {
      Shard.Bridge.haptic(1);
      Shard.Net.togglePause();
    });
    dom.btnDlCancel.addEventListener('click', () => {
      Shard.Bridge.haptic(1);
      Shard.Net.cancelDownloads();
      closeDlSheet(false);
    });

    dom.btnSheetPlay.addEventListener('click', (e) => { e.stopPropagation(); Shard.Audio.togglePlay(); });
    dom.btnSheetPrev.addEventListener('click', (e) => { e.stopPropagation(); ui.pendingTrackDir = 'prev'; Shard.Audio.prev(); });
    dom.btnSheetNext.addEventListener('click', (e) => { e.stopPropagation(); ui.pendingTrackDir = 'next'; Shard.Audio.next(); });
    dom.btnShuffle.addEventListener('click', (e) => { e.stopPropagation(); Shard.Audio.toggleShuffle(); });
    dom.btnRepeat.addEventListener('click', (e) => { e.stopPropagation(); Shard.Audio.cycleRepeat(); });
    dom.btnLyrics.addEventListener('click', (e) => { e.stopPropagation(); openLyricsSheet(true); });

    dom.backdrop.addEventListener('click', () => {
      if (ui.dlSheetOpen) closeDlSheet(true);
      else if (ui.lyricsOpen) closeLyricsSheet(true);
      else if (ui.queueOpen) closeQueueSheet(true);
      else if (ui.sheetOpen) closePlayerSheet(true);
    });

    document.addEventListener('click', (e) => {
      if (ui.sortMenuOpen && !e.target.closest('#pl-sort-dropdown')) {
        ui.sortMenuOpen = false;
        updateSortControlsUi(Shard.Store.getState());
      }
    });

    dom.queueList.addEventListener('click', (e) => {
      const row = e.target.closest('[data-q-index]');
      if (!row) return;
      const idx = Number(row.dataset.qIndex);
      if (Number.isFinite(idx) && idx >= 0) {
        ui.pendingTrackDir = 'fade';
        Shard.Audio.jumpToQueue(idx);
      }
    });

    dom.lyricsBody.addEventListener('click', (e) => {
      const lineEl = e.target.closest('[data-lyric-time]');
      if (!lineEl) return;
      const tSec = Number(lineEl.dataset.lyricTime);
      if (Number.isFinite(tSec) && tSec >= 0) {
        ui.lyricsBrowsingUntil = 0;
        Shard.Bridge.haptic(1);
        Shard.Audio.seek(tSec);
      }
    });
    dom.lyricsBody.addEventListener('touchstart', () => {
      ui.lyricsBrowsingUntil = Date.now() + 4500;
    }, { passive: true });

    dom.viewStage.addEventListener('input', (e) => {
      if (!activePane().contains(e.target)) return;
      if (e.target.id === 'input-search') {
        ui.searchQuery = e.target.value;
        const source = Shard.Store.getState().settings.searchSource || 'ytm';
        if (source === 'local') {
          ui.searchMode = Boolean(ui.searchQuery.trim());
          updateMainSearchBtn();
          const body = $('local-search-body');
          if (body) body.innerHTML = buildLocalSearchBodyHtml(Shard.Store.getState());
        } else {
          if (ui.searchMode) ui.searchMode = false;
          updateMainSearchBtn();
        }
      } else if (e.target.id === 'input-pl-search') {
        ui.plQuery = e.target.value;
        ui.plSearchMode = Boolean(ui.plQuery.trim());
        updatePlSearchBtn();
        updatePlaylistListOnly(false);
      }
    });

    dom.viewStage.addEventListener('change', (e) => {
      if (!activePane().contains(e.target)) return;
      if (e.target.dataset.action === 'artist-check-alb' && ui.remoteView?.type === 'artist') {
        const id = e.target.dataset.id;
        if (e.target.checked) ui.remoteView.selectedIds.add(id);
        else ui.remoteView.selectedIds.delete(id);
        const dlBtn = $('btn-artist-dl-selected');
        if (dlBtn) {
          dlBtn.disabled = ui.remoteView.selectedIds.size === 0;
        }
      }
    });

    dom.viewStage.addEventListener('submit', (e) => {
      e.preventDefault();
      if (!activePane().contains(e.target)) return;
      if (e.target.id === 'form-search') {
        const inp = $('input-search');
        if (inp) {
          ui.searchQuery = inp.value;
          parkCursorAtEnd(inp);
          inp.blur();
        }
        runSearch(false, 'swap');
      } else if (e.target.id === 'form-pl-search') {
        const inp = $('input-pl-search');
        if (inp) {
          parkCursorAtEnd(inp);
          inp.blur();
        }
      }
    });

    const playOrOpenSheet = (tracks, idx, st, opts = {}) => {
      const target = tracks[idx];
      if (target && isTrackCurrentlyPlaying(target, st)) {
        openPlayerSheet(true);
        return;
      }
      ui.pendingTrackDir = 'fade';
      Shard.Audio.setQueueAndPlay(tracks, idx, { autoplay: true, ...opts });
    };

    dom.viewStage.addEventListener('click', async (e) => {
      if (Date.now() < ui.blockViewClickUntil) return;
      if (!activePane().contains(e.target)) return;

      if (e.target.closest('#btn-search-act')) {
        const inp = $('input-search');
        const source = Shard.Store.getState().settings.searchSource || 'ytm';
        if (source === 'local' || ui.searchMode) {
          ui.searchReqId++;
          ui.searchMode = false;
          ui.searchQuery = '';
          ui.searchResults = [];
          ui.searchNextPage = null;
          ui.searchError = '';
          ui.searchLoading = false;
          if (inp) inp.value = '';
          updateMainSearchBtn();
          renderView(null, { animateBody: 'swap' });
          focusInputAtEnd($('input-search'));
        } else {
          if (inp) {
            ui.searchQuery = inp.value;
            parkCursorAtEnd(inp);
            inp.blur();
          }
          runSearch(false, 'swap');
        }
        return;
      }

      if (e.target.closest('#btn-pl-search-act')) {
        const inp = $('input-pl-search');
        if (ui.plSearchMode) {
          ui.plSearchMode = false;
          ui.plQuery = '';
          if (inp) { inp.value = ''; focusInputAtEnd(inp); }
          updatePlSearchBtn();
          updatePlaylistListOnly(true);
        } else if (inp && inp.value.trim()) {
          ui.plSearchMode = true;
          updatePlSearchBtn();
          parkCursorAtEnd(inp);
          inp.blur();
        }
        return;
      }

      const el = e.target.closest('[data-action]');
      if (!el) return;
      const action = el.dataset.action;
      const st = Shard.Store.getState();

      if (action === 'retry-scan') {
        refreshLibrary(false, true);
      } else if (action === 'pick-search-tab') {
        switchSearchTabTo(el.dataset.tab);
      } else if (action === 'toggle-sort-menu') {
        e.stopPropagation();
        ui.sortMenuOpen = !ui.sortMenuOpen;
        updateSortControlsUi(st);
      } else if (action === 'pick-pl-sort') {
        e.stopPropagation();
        const val = el.dataset.val;
        ui.sortMenuOpen = false;
        if (val === 'random') ui.plRandomSeed = Date.now() >>> 0;
        Shard.Store.setSetting('playlistSort', val);
        Shard.Bridge.haptic(1);
        updateSortControlsUi(Shard.Store.getState());
        updatePlaylistListOnly(true);
      } else if (action === 'toggle-sort-rev') {
        e.stopPropagation();
        const nextRev = !Boolean(st.settings.playlistSortRev);
        if (st.settings.playlistSort === 'random') ui.plRandomSeed = Date.now() >>> 0;
        Shard.Store.setSetting('playlistSortRev', nextRev);
        Shard.Bridge.haptic(1);
        updateSortControlsUi(Shard.Store.getState());
        updatePlaylistListOnly(true);
      } else if (action === 'play-all') {
        const tracks = st.trackOrder.map((id) => st.tracks[id]).filter(Boolean);
        playOrOpenSheet(tracks, Number(el.dataset.index) || 0, st, { queueSource: 'all' });
      } else if (action === 'play-pl-order' || action === 'play-pl-shuffle') {
        e.stopPropagation();
        const name = decodeURIComponent(el.dataset.pl);
        const pl = Shard.Store.getPlaylist(name);
        if (!pl || !pl.trackIds.length) return;
        Shard.Bridge.haptic(1);
        const tracks = pl.trackIds.map((id) => st.tracks[id]).filter(Boolean);
        const shuffle = action === 'play-pl-shuffle';
        ui.pendingTrackDir = 'fade';
        Shard.Audio.setQueueAndPlay(tracks, shuffle ? -1 : 0, {
          autoplay: true,
          forceShuffle: shuffle,
          queueSource: `playlist:${pl.name}`
        });
      } else if (action === 'open-pl' || action === 'open-pl-from-search') {
        closeInlineSearch(true);
        ui.searchOpen = false;
        ui.openLocalAlbum = null;
        ui.openPlaylist = decodeURIComponent(el.dataset.pl);
        ui.plQuery = '';
        ui.plSearchMode = false;
        ui.sortMenuOpen = false;
        renderView('push');
      } else if (action === 'open-pl-album') {
        const pl = Shard.Store.getPlaylist(ui.openPlaylist);
        if (!pl) return;
        const { albums } = getPlaylistAlbumsLayout(pl, st);
        const alb = albums[Number(el.dataset.idx)];
        if (!alb) return;
        ui.sortMenuOpen = false;
        ui.openLocalAlbum = { name: alb.name, playlistName: pl.name, trackIds: alb.trackIds.slice() };
        renderView('push');
      } else if (action === 'play-pl-album-quick') {
        e.stopPropagation();
        const pl = Shard.Store.getPlaylist(ui.openPlaylist);
        if (!pl) return;
        const { albums } = getPlaylistAlbumsLayout(pl, st);
        const alb = albums[Number(el.dataset.idx)];
        if (!alb || !alb.trackIds.length) return;
        Shard.Bridge.haptic(1);
        const tracks = alb.trackIds.map((id) => st.tracks[id]).filter(Boolean);
        ui.pendingTrackDir = 'fade';
        Shard.Audio.setQueueAndPlay(tracks, playAllStartIndex(st), {
          autoplay: true,
          queueSource: `album:${alb.name}`
        });
      } else if (action === 'open-local-album') {
        closeInlineSearch(true);
        ui.searchOpen = false;
        ui.openPlaylist = null;
        ui.openLocalAlbum = decodeURIComponent(el.dataset.alb);
        renderView('push');
      } else if (action === 'play-local-alb-quick') {
        e.stopPropagation();
        const alb = Shard.Store.getLocalAlbum(decodeURIComponent(el.dataset.alb));
        if (!alb || !alb.trackIds.length) return;
        Shard.Bridge.haptic(1);
        const tracks = alb.trackIds.map((id) => st.tracks[id]).filter(Boolean);
        ui.pendingTrackDir = 'fade';
        Shard.Audio.setQueueAndPlay(tracks, playAllStartIndex(st), {
          autoplay: true,
          queueSource: `album:${alb.name}`
        });
      } else if (action === 'play-local-alb-all') {
        const alb = resolveOpenLocalAlbum(st);
        if (!alb || !alb.trackIds.length) return;
        Shard.Bridge.haptic(1);
        const tracks = alb.trackIds.map((id) => st.tracks[id]).filter(Boolean);
        ui.pendingTrackDir = 'fade';
        Shard.Audio.setQueueAndPlay(tracks, playAllStartIndex(st), {
          autoplay: true,
          queueSource: `album:${alb.name}`
        });
      } else if (action === 'play-local-alb-track') {
        const alb = resolveOpenLocalAlbum(st);
        if (!alb) return;
        const tracks = alb.trackIds.map((id) => st.tracks[id]).filter(Boolean);
        playOrOpenSheet(tracks, Number(el.dataset.index) || 0, st, { queueSource: `album:${alb.name}` });
      } else if (action === 'play-pl-current') {
        const pl = Shard.Store.getPlaylist(ui.openPlaylist);
        if (!pl) return;
        Shard.Bridge.haptic(1);
        const tracks = getSortedPlaylistIds(pl, st).map((id) => st.tracks[id]).filter(Boolean);
        ui.pendingTrackDir = 'fade';
        Shard.Audio.setQueueAndPlay(tracks, playAllStartIndex(st), {
          autoplay: true,
          queueSource: `playlist:${pl.name}`
        });
      } else if (action === 'play-pl-track') {
        const pl = Shard.Store.getPlaylist(ui.openPlaylist);
        if (!pl) return;
        const tracks = getSortedPlaylistIds(pl, st).map((id) => st.tracks[id]).filter(Boolean);
        playOrOpenSheet(tracks, Number(el.dataset.index) || 0, st, { queueSource: `playlist:${pl.name}` });
      } else if (action === 'play-local-search') {
        const { trackIds } = getLocalSearchMatches(st);
        const tracks = trackIds.map((id) => st.tracks[id]).filter(Boolean);
        playOrOpenSheet(tracks, Number(el.dataset.index) || 0, st, { queueSource: 'custom' });
      } else if (action === 'play-remote-search') {
        const tracksOnly = ui.searchResults.filter((x) => x.kind === 'track');
        const target = ui.searchResults[Number(el.dataset.idx)];
        const startIdx = Math.max(0, tracksOnly.indexOf(target));
        playOrOpenSheet(tracksOnly, startIdx, st, { queueSource: 'remote' });
      } else if (action === 'play-remote-album') {
        const tracks = ui.remoteView?.data?.tracks || [];
        playOrOpenSheet(tracks, Number(el.dataset.idx) || 0, st, { forceShuffle: false, queueSource: 'remote' });
      } else if (action === 'play-remote-album-all') {
        const tracks = ui.remoteView?.data?.tracks || [];
        if (tracks.length) {
          Shard.Bridge.haptic(1);
          ui.pendingTrackDir = 'fade';
          Shard.Audio.setQueueAndPlay(tracks, 0, { autoplay: true, forceShuffle: false, queueSource: 'remote' });
        }
      } else if (action === 'play-remote-artist') {
        const tracks = ui.remoteView?.data?.tracks || [];
        playOrOpenSheet(tracks, Number(el.dataset.idx) || 0, st, { queueSource: 'remote' });
      } else if (action === 'toggle-source') {
        const cur = st.settings.searchSource || 'ytm';
        const next = SOURCE_ORDER[(SOURCE_ORDER.indexOf(cur) + 1) % SOURCE_ORDER.length];
        ui.searchReqId++;
        ui.searchLoading = false;
        ui.searchError = '';
        Shard.Store.setSetting('searchSource', next);
        const toggleBtn = $('btn-source-toggle');
        if (toggleBtn) {
          toggleBtn.textContent = SOURCE_LABEL[next] || 'ytm';
          pulseClass(toggleBtn, 'is-flipping', 220);
        }
        syncSearchTabsUi(0, false);
        if (ui.searchQuery.trim()) {
          runSearch(false, 'swap');
        } else {
          ui.searchResults = [];
          ui.searchNextPage = null;
          renderView(null, { animateBody: 'swap' });
        }
      } else if (action === 'search-more') {
        loadMoreSearch();
      } else if (action === 'artist-more-albums') {
        loadMoreArtistAlbums();
      } else if (action === 'dl-search-track') {
        e.stopPropagation();
        const item = ui.searchResults[Number(el.dataset.idx)];
        if (item) {
          Shard.Net.enqueueTracks([item]);
          patchDownloadButtonsInPlace();
        }
      } else if (action === 'open-remote-album') {
        const idx = Number(el.dataset.idx);
        const fromArtist = el.dataset.source === 'artist' ? ui.remoteView : null;
        const list = fromArtist ? fromArtist.data.albums : ui.searchResults;
        if (list[idx]) openRemoteAlbum(list[idx], fromArtist);
      } else if (action === 'dl-remote-album-quick') {
        e.stopPropagation();
        const idx = Number(el.dataset.idx);
        const list = el.dataset.source === 'artist' ? ui.remoteView.data.albums : ui.searchResults;
        const alb = list[idx];
        if (alb) {
          el.innerHTML = SVG_DOTS;
          el.disabled = true;
          try {
            const source = st.settings.searchSource || 'ytm';
            await Shard.Net.enqueueAlbumById(alb.id, alb.title, alb.artist, alb.source || source);
          } catch (err) {
            ui.searchError = err.message;
          }
          patchDownloadButtonsInPlace();
        }
      } else if (action === 'open-remote-artist') {
        const item = ui.searchResults[Number(el.dataset.idx)];
        if (item) openRemoteArtist(item);
      } else if (action === 'dl-current-album') {
        if (ui.remoteView?.type === 'album') {
          Shard.Net.enqueueTracks(ui.remoteView.data.tracks);
          el.classList.add('is-done-fade');
          patchDownloadButtonsInPlace();
        }
      } else if (action === 'dl-album-track') {
        e.stopPropagation();
        const t = ui.remoteView?.data?.tracks?.[Number(el.dataset.idx)];
        if (t) { Shard.Net.enqueueTracks([t]); patchDownloadButtonsInPlace(); }
      } else if (action === 'dl-artist-track') {
        e.stopPropagation();
        const t = ui.remoteView?.data?.tracks?.[Number(el.dataset.idx)];
        if (t) { Shard.Net.enqueueTracks([t]); patchDownloadButtonsInPlace(); }
      } else if (action === 'artist-toggle-select') {
        if (ui.remoteView?.type === 'artist') {
          ui.remoteView.selectMode = !ui.remoteView.selectMode;
          ui.remoteView.selectedIds.clear();
          renderView();
        }
      } else if (action === 'artist-select-all') {
        if (ui.remoteView?.type === 'artist') {
          ui.remoteView.data.albums.forEach((a) => ui.remoteView.selectedIds.add(a.id));
          renderView();
        }
      } else if (action === 'artist-dl-selected') {
        if (ui.remoteView?.type === 'artist') {
          const chosen = ui.remoteView.data.albums.filter((a) => ui.remoteView.selectedIds.has(a.id));
          ui.remoteView.selectMode = false;
          ui.remoteView.selectedIds.clear();
          renderView();
          Shard.Net.enqueueAlbumsBatch(chosen);
        }
      }
    });

    Shard.Store.subscribe((_, reason) => {
      if (reason === 'playback:mode') {
        renderDockMeta();
        return;
      }
      if (reason === 'playback:track') {
        renderDockMeta();
        updatePlayingHighlight();
        return;
      }
      if (reason === 'settings') return;
      renderDockMeta();
      if (!isEditingInput()) {
        renderView();
      }
    });

    Shard.Net.subscribe((snap) => {
      renderDownloadBar();
      renderDockMeta();
      const sig = `${snap.done}:${snap.failed}:${snap.pending}`;
      if (sig !== ui.lastDlRenderSig) {
        ui.lastDlRenderSig = sig;
        if (ui.searchOpen) {
          patchDownloadButtonsInPlace();
        }
      }
    });

    Shard.Audio.subscribe((type, payload) => {
      if (type === 'time') renderDockTime(payload);
      else if (type === 'state' || type === 'error') {
        renderDockMeta();
        renderDockTime(payload);
      }
    });
  }

  function boot() {
    cacheDom();
    applyWaveformHeights(Array(WAVE_COUNT).fill(18));
    bindEvents();
    bindGestures();
    Shard.Audio.init();
    Shard.Net.init();
    renderDockMeta();
    renderDownloadBar();
    renderDockTime(Shard.Audio.getSnapshot());
    syncCanGoBack();
    if (isNewYearSeason()) {
      setSnowEnabled(true);
    }
    refreshLibrary(false, true);
  }

  document.addEventListener('DOMContentLoaded', boot);
})(window);
