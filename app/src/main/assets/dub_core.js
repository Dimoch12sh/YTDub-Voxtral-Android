(function () {
  if (window.__ytDubVoxtralLoaded) return;
  window.__ytDubVoxtralLoaded = true;

  // Adaptive dubbing scheduler ported from the desktop extension.
  const RATE_MIN = 0.95;
  const RATE_MAX = 1.35;
  const RATE_HARD_MAX = 1.8;
  const VIDEO_RATE_MIN = 0.8;
  const VIDEO_RATE_STEP = 0.02;
  const LAG_MAX_MS = 2000;
  const LOOKAHEAD = 3;
  const CATCHUP_MS = LAG_MAX_MS + 500;
  const PREROLL_MAX_MS = 1000;
  const PREFETCH_MIN = 2;
  const PREFETCH_MAX = 6;
  const TTS_AHEAD_SEC = 25;
  const IDLE_DELAY_MS = 500;
  const HOLD_TIMEOUT_MS = 15000;
  const LEAD_MS = 300;
  const SLOT_MIN_SEC = 0.8;

  const state = {
    enabled: false,
    videoId: "",
    cues: [],
    audioInfo: {},
    audioPromises: {},
    ttsFailed: {},
    nextIdx: 0,
    queue: [],
    speaking: false,
    speakingIdx: -1,
    playToken: 0,
    translating: false,
    holding: false,
    holdResume: false,
    holdSince: 0,
    audioWaitIdx: -1,
    audioWaitSince: 0,
    baseRate: 1,
    targetRate: 1,
    seenRate: 1,
    expectRate: null,
    tooFast: false,
    fitRun: 0,
    lastT: null,
    duckVol: 0.2,
    volume: 1,
    busyAt: 0,
    audioPaused: false,
    timer: null,
    controlTimer: null,
    ttsSeq: 0,
    loadingVideo: "",
    failedVideo: "",
    failedAt: 0,
  };

  function status(msg) {
    try { AndroidBridge.setStatus(String(msg || "")); } catch (e) {}
  }

  function showSub(text) {
    try { AndroidBridge.setSubtitle(String(text || "")); } catch (e) {}
  }

  function getVideoId() {
    try {
      const u = new URL(location.href);
      if (u.hostname.includes("youtu.be")) return u.pathname.replace(/^\//, "").split("?")[0];
      const v = u.searchParams.get("v");
      if (v) return v;
      const m = u.pathname.match(/\/shorts\/([a-zA-Z0-9_-]{11})/);
      if (m) return m[1];
    } catch (e) {}
    return "";
  }

  function getVideoEl() {
    return document.querySelector("video");
  }

  function clamp(v, lo, hi) {
    return Math.max(lo, Math.min(hi, v));
  }

  function mergeCues(cues) {
    const merged = [];
    for (const c of cues) {
      if (!c || !c.orig) continue;
      const prev = merged[merged.length - 1];
      if (prev && prev.orig.length < 70 && (c.start - prev.end) < 0.7 && (c.end - prev.start) < 6.5) {
        prev.orig = (prev.orig + " " + c.orig).trim();
        prev.end = c.end;
      } else {
        merged.push({ start: c.start, end: c.end, orig: c.orig, tr: "" });
      }
    }
    for (const c of merged) c.slot = Math.max(SLOT_MIN_SEC, c.end - c.start);
    return merged;
  }

  async function fetchCaptionsNative(videoId) {
    const raw = await new Promise((resolve) => {
      window.__ytDubCapCb = resolve;
      AndroidBridge.fetchCaptions(videoId, "__ytDubCapCb");
    });
    const resp = JSON.parse(raw);
    if (resp.error) throw new Error(resp.error);
    return Array.isArray(resp.cues) ? resp.cues : [];
  }

  function extractCaptionTracksFromDom() {
    try {
      const tracks = window.ytInitialPlayerResponse?.captions?.playerCaptionsTracklistRenderer?.captionTracks;
      if (Array.isArray(tracks) && tracks.length) return tracks;
    } catch (e) {}
    return [];
  }

  async function fetchCaptionsDomFallback() {
    const tracks = extractCaptionTracksFromDom();
    if (!tracks.length) return [];
    const pref = tracks.find((t) => !t.kind) || tracks[0];
    const sep = pref.baseUrl.includes("?") ? "&" : "?";
    const res = await fetch(pref.baseUrl + sep + "fmt=json3", { credentials: "include" });
    if (!res.ok) return [];
    const data = await res.json();
    const out = [];
    for (const ev of (Array.isArray(data.events) ? data.events : [])) {
      if (!ev.segs) continue;
      const text = ev.segs.map((x) => x.utf8 || "").join("").replace(/\s+/g, " ").trim();
      if (!text) continue;
      const start = (ev.tStartMs || 0) / 1000;
      const dur = Math.max(0.8, (ev.dDurationMs || 2500) / 1000);
      out.push({ start, end: start + dur, orig: text });
    }
    return out;
  }

  function cancelSpeech() {
    state.playToken++;
    state.queue = [];
    state.speaking = false;
    state.speakingIdx = -1;
    state.audioPaused = false;
    state.holdResume = false;
    state.holding = false;
    state.audioWaitIdx = -1;
    state.audioWaitSince = 0;
    showSub("");
    try { AndroidBridge.stopAudio(); } catch (e) {}
    state.targetRate = state.baseRate;
  }

  function resetVideoState(videoId) {
    cancelSpeech();
    state.videoId = videoId;
    state.cues = [];
    state.audioInfo = {};
    state.audioPromises = {};
    state.ttsFailed = {};
    state.nextIdx = 0;
    state.translating = false;
    state.tooFast = false;
    state.fitRun = 0;
    state.lastT = null;
    state.baseRate = state.targetRate = state.seenRate = getVideoEl()?.playbackRate || 1;
    state.expectRate = null;
    state.volume = 1;
    state.busyAt = 0;
    state.failedVideo = "";
    showSub("");
  }

  async function loadAndTranslate(videoId) {
    if (state.loadingVideo === videoId) return;
    resetVideoState(videoId);
    state.loadingVideo = videoId;
    state.translating = true;
    status("1/3 Шукаю субтитри (" + videoId + ")...");

    let rawCues = [];
    let lastErr = "";
    try {
      rawCues = await fetchCaptionsNative(videoId);
    } catch (e) {
      lastErr = e.message || String(e);
    }
    if (!rawCues.length) {
      try {
        rawCues = await fetchCaptionsDomFallback();
      } catch (e) {
        if (!lastErr) lastErr = e.message || String(e);
      }
    }
    if (!rawCues.length) {
      state.loadingVideo = "";
      state.translating = false;
      state.videoId = "";
      state.failedVideo = videoId;
      state.failedAt = Date.now();
      status("Субтитри не отримано: " + (lastErr || "порожньо"));
      return;
    }

    state.cues = mergeCues(rawCues);
    const startAt = getVideoEl()?.currentTime || 0;
    state.nextIdx = state.cues.findIndex((c) => c.end >= startAt - 0.15);
    if (state.nextIdx < 0) state.nextIdx = state.cues.length;
    status("2/3 Знайдено " + state.cues.length + " фраз. Шлю в OpenRouter...");

    const batchSize = 12;
    try {
      for (let i = 0; i < state.cues.length; i += batchSize) {
        if (state.videoId !== videoId || !state.enabled) break;
        const slice = state.cues.slice(i, i + batchSize).map((c, idx) => ({ i: i + idx, t: c.orig }));
        try {
          const raw = await new Promise((resolve) => {
            window.__ytDubTrCb = resolve;
            AndroidBridge.translateBatch(JSON.stringify(slice), "__ytDubTrCb");
          });
          const resp = JSON.parse(raw);
          if (resp.error) {
            status("Помилка OpenRouter: " + resp.error);
            break;
          }
          for (const item of resp.items || []) {
            if (state.cues[item.i] && typeof item.t === "string") state.cues[item.i].tr = item.t;
          }
          status("3/3 Перекладено " + Math.min(i + batchSize, state.cues.length) + "/" + state.cues.length);
          prefetch();
        } catch (e) {
          status("Помилка JSON перекладу: " + e.message);
          break;
        }
      }
    } finally {
      state.translating = false;
      state.loadingVideo = "";
      if (state.enabled && state.videoId === videoId) {
        prefetch();
        tick();
      }
    }
  }

  function audioWaitMs(idx) {
    const seg = state.cues[idx];
    if (!seg || !seg.tr || state.audioInfo[idx] || seg._skip) return null;
    if (state.audioWaitIdx !== idx) {
      state.audioWaitIdx = idx;
      state.audioWaitSince = Date.now();
    }
    return Date.now() - state.audioWaitSince;
  }

  function waitingForAudio(idx) {
    const seg = state.cues[idx];
    return !!seg && !!seg.tr && !state.audioInfo[idx] && !seg._skip;
  }

  function blocker(idx) {
    const seg = state.cues[idx];
    if (!seg) return null;
    if (!seg.tr) return state.translating ? "Перекладаю" : null;
    if (waitingForAudio(idx)) return state.ttsFailed[idx] ? "Повторюю озвучку" : "Готую озвучку";
    return null;
  }

  function loadAudio(idx) {
    if (state.audioInfo[idx]) return Promise.resolve(state.audioInfo[idx]);
    if (state.audioPromises[idx]) return state.audioPromises[idx];
    const seg = state.cues[idx];
    if (!seg || !seg.tr) return Promise.reject(new Error("Немає перекладу"));
    const requestVideoId = state.videoId;

    const cbName = "__ytDubTtsCb_" + (++state.ttsSeq);
    const promise = new Promise((resolve, reject) => {
      let done = false;
      const finish = (fn, value) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        try { delete window[cbName]; } catch (e) { window[cbName] = undefined; }
        fn(value);
      };
      const timer = setTimeout(() => finish(reject, new Error("TTS timeout")), 20000);
      window[cbName] = function (raw) {
        try {
          const resp = typeof raw === "string" ? JSON.parse(raw) : raw;
          if (!resp || !resp.ok) return finish(reject, new Error(resp?.error || "TTS error"));
          if (state.videoId !== requestVideoId) return finish(reject, new Error("audio superseded"));
          const duration = Math.max(0.3, Number(resp.durationMs || 0) / 1000);
          const info = { duration };
          state.audioInfo[idx] = info;
          delete state.ttsFailed[idx];
          finish(resolve, info);
        } catch (e) {
          finish(reject, e);
        }
      };
      try {
        AndroidBridge.synthesizeTts(requestVideoId + "_" + idx, seg.tr, cbName);
      } catch (e) {
        finish(reject, e);
      }
    });
    state.audioPromises[idx] = promise;
    promise.catch(() => {
      if (state.videoId === requestVideoId) {
        state.ttsFailed[idx] = Date.now();
        delete state.audioPromises[idx];
      }
    });
    return promise;
  }

  function prefetch() {
    if (!state.enabled || !state.cues.length) return;
    const v = getVideoEl();
    if (!v) return;
    const endMs = (v.currentTime || 0) * 1000 + TTS_AHEAD_SEC * 1000 * Math.max(1, state.baseRate || v.playbackRate || 1);
    let n = 0;
    for (let i = state.nextIdx; i < state.cues.length && n < PREFETCH_MAX; i++) {
      const seg = state.cues[i];
      if (n >= PREFETCH_MIN && seg.start * 1000 > endMs) break;
      if (!seg.tr) continue;
      n++;
      if (seg._skip) continue;
      if (state.ttsFailed[i] && Date.now() - state.ttsFailed[i] < 5000) continue;
      if (!state.audioInfo[i] && !state.audioPromises[i]) loadAudio(i).catch(() => {});
    }
  }

  function borrowSec(idx) {
    if (state.queue.length) return 0;
    let slack = 0;
    let i = idx + 1;
    let n = 0;
    for (; n < LOOKAHEAD && i < state.cues.length; n++, i++) {
      const sg = state.cues[i];
      if (!sg.tr && state.translating) break;
      const info = state.audioInfo[i];
      const d = sg.tr && !sg._skip && info ? info.duration * state.baseRate : sg.slot;
      slack += Math.max(0, sg.slot - d);
    }
    if (n < LOOKAHEAD && i >= state.cues.length) slack = Infinity;
    return Math.min(LAG_MAX_MS / 1000, slack);
  }

  function planRate(idx, dur1) {
    const v = getVideoEl();
    const seg = state.cues[idx];
    const base = Math.max(0.25, state.baseRate);
    const availV = Math.max(0.6, seg.start + seg.slot - (v?.currentTime || 0));
    const fit = (rate, avail) => (dur1 * rate) / avail;
    if (fit(base, availV) <= RATE_MAX) {
      return { video: base, voice: clamp(fit(base, availV), RATE_MIN, RATE_MAX), tooFast: false };
    }
    const avail = availV + borrowSec(idx);
    if (fit(base, avail) <= RATE_MAX) return { video: base, voice: RATE_MAX, tooFast: false };
    const video = clamp((avail * RATE_MAX) / dur1, base * VIDEO_RATE_MIN, base);
    const rawVoice = fit(video, avail);
    return { video, voice: clamp(rawVoice, RATE_MIN, RATE_HARD_MAX), tooFast: rawVoice > RATE_HARD_MAX };
  }

  function noteTooFast(tooFast) {
    if (tooFast) state.fitRun = 0;
    else if (++state.fitRun < 3) return;
    state.tooFast = !!tooFast;
  }

  function prerollMs(idx) {
    const seg = state.cues[idx];
    if (!seg || !seg.tr || state.speaking || state.queue.length) return 0;
    const info = state.audioInfo[idx];
    if (!info) return 0;
    const needMs = (info.duration * state.baseRate / RATE_MAX - seg.slot) * 1000;
    if (needMs <= 0) return 0;
    const prev = state.cues[idx - 1];
    const gapMs = prev && prev.end > prev.start ? (seg.start - prev.end) * 1000 : PREROLL_MAX_MS;
    return Math.max(0, Math.min(needMs, gapMs, PREROLL_MAX_MS));
  }

  function dropLate() {
    const v = getVideoEl();
    if (!v || !state.tooFast) return;
    const t = v.currentTime * 1000;
    while (state.queue.length) {
      const idx = state.queue[0];
      const seg = state.cues[idx];
      if (t - seg.start * 1000 <= CATCHUP_MS) break;
      state.queue.shift();
      seg._skip = true;
    }
  }

  function speakNext() {
    if (state.speaking) return;
    dropLate();
    const idx = state.queue.shift();
    if (idx == null) {
      showSub("");
      state.targetRate = state.baseRate;
      return;
    }
    const seg = state.cues[idx];
    if (!seg || !seg.tr || seg._skip) return speakNext();
    state.speaking = true;
    state.speakingIdx = idx;
    speakCloud(idx, state.playToken);
  }

  async function speakCloud(idx, token) {
    const seg = state.cues[idx];
    let info;
    try {
      info = await loadAudio(idx);
    } catch (e) {
      if (token !== state.playToken) return;
      state.speaking = false;
      state.speakingIdx = -1;
      status("TTS помилка: " + (e.message || e));
      speakNext();
      return;
    }
    if (token !== state.playToken) return;
    const plan = planRate(idx, info.duration);
    noteTooFast(plan.tooFast);
    state.targetRate = plan.video;
    state.busyAt = performance.now();
    showSub(seg.tr);
    status("Озвучую " + (idx + 1) + "/" + state.cues.length + " · " + plan.voice.toFixed(2) + "×");
    const cbName = "__ytDubAudioDone_" + token + "_" + idx;
    window[cbName] = function () {
      try { delete window[cbName]; } catch (e) { window[cbName] = undefined; }
      if (token !== state.playToken) return;
      state.speaking = false;
      state.speakingIdx = -1;
      showSub("");
      speakNext();
      if (!state.speaking) state.targetRate = state.baseRate;
    };
    try {
      AndroidBridge.playCachedTts(state.videoId + "_" + idx, plan.voice, cbName);
    } catch (e) {
      state.speaking = false;
      state.speakingIdx = -1;
      status("Помилка відтворення: " + (e.message || e));
      speakNext();
    }
  }

  function hold(msg) {
    const v = getVideoEl();
    if (!v) return;
    if (!state.holding) {
      state.holdResume = !v.paused;
      state.holdSince = Date.now();
    }
    state.holding = true;
    if (!v.paused) v.pause();
    const waited = state.audioWaitIdx === state.nextIdx && state.audioWaitSince
      ? Math.floor((Date.now() - state.audioWaitSince) / 1000)
      : Math.floor((Date.now() - state.holdSince) / 1000);
    status(msg + " " + waited + " с");
    showSub("⏳ " + msg + "…");
  }

  function releaseHold() {
    const v = getVideoEl();
    state.holding = false;
    state.audioWaitIdx = -1;
    state.audioWaitSince = 0;
    showSub("");
    if (v && state.holdResume) v.play().catch(() => {});
    state.holdResume = false;
  }

  function giveUpWaiting(idx) {
    const waited = audioWaitMs(idx);
    if (waited == null || waited < HOLD_TIMEOUT_MS) return false;
    const seg = state.cues[idx];
    if (seg) seg._skip = true;
    status("TTS не встиг: фразу пропущено");
    return true;
  }

  function resync() {
    cancelSpeech();
    const v = getVideoEl();
    const t = v ? v.currentTime : 0;
    state.nextIdx = state.cues.findIndex((c) => c.end >= t - 0.15);
    if (state.nextIdx < 0) state.nextIdx = state.cues.length;
    state.lastT = v ? t * 1000 : null;
    state.audioWaitIdx = -1;
    state.audioWaitSince = 0;
    state.tooFast = false;
    state.fitRun = 0;
    prefetch();
  }

  function rateStep() {
    if (!state.enabled) return;
    const v = getVideoEl();
    if (!v) return;
    if (state.seenRate != null && Math.abs(v.playbackRate - state.seenRate) >= 0.004) {
      state.baseRate = state.targetRate = state.seenRate = v.playbackRate;
      state.expectRate = null;
      state.fitRun = 0;
    }
    if (Math.abs(state.targetRate - v.playbackRate) < 0.004) return;
    const d = state.targetRate - v.playbackRate;
    const r = Math.abs(d) <= VIDEO_RATE_STEP ? state.targetRate : v.playbackRate + Math.sign(d) * VIDEO_RATE_STEP;
    state.expectRate = r;
    try { v.playbackRate = r; } catch (e) {}
    state.seenRate = v.playbackRate;
  }

  function targetVolume() {
    if (!state.enabled) return 1;
    const now = performance.now();
    if (state.speaking || state.queue.length) state.busyAt = now;
    return now - state.busyAt > IDLE_DELAY_MS ? 1 : clamp(state.duckVol, 0, 1);
  }

  function controlStep() {
    if (!state.enabled) return;
    const v = getVideoEl();
    if (!v) return;
    const target = targetVolume();
    const d = target - state.volume;
    state.volume += d < 0 ? Math.max(d, -0.08) : Math.min(d, 0.03);
    if (Math.abs(v.volume - state.volume) > 0.005) {
      try { v.volume = clamp(state.volume, 0, 1); } catch (e) {}
    }
    rateStep();
  }

  function tick() {
    if (!state.enabled) return;
    const vid = getVideoId();
    if (!vid) {
      cancelSpeech();
      showSub("");
      status("Відкрий відео на YouTube");
      return;
    }
    if (vid !== state.videoId && vid !== state.loadingVideo) {
      if (state.failedVideo === vid && Date.now() - state.failedAt < 10000) return;
      loadAndTranslate(vid);
      return;
    }
    const v = getVideoEl();
    if (!v || !state.cues.length) return;
    if (v !== state.boundVideo) {
      state.boundVideo = v;
      v.addEventListener("seeking", resync);
      state.baseRate = state.targetRate = state.seenRate = v.playbackRate || 1;
    }

    prefetch();
    if (state.holding) {
      if (!v.paused) v.pause();
      const idx = state.nextIdx;
      const why = blocker(idx);
      if (!why) releaseHold();
      else if (waitingForAudio(idx) && giveUpWaiting(idx)) {
        state.nextIdx++;
        releaseHold();
      } else {
        hold(why);
        return;
      }
      return;
    }
    if (v.paused && !v.ended) {
      if (state.speaking && !state.audioPaused) {
        try { AndroidBridge.pauseAudio(); } catch (e) {}
        state.audioPaused = true;
      }
      return;
    }
    if (state.audioPaused) {
      try { AndroidBridge.resumeAudio(); } catch (e) {}
      state.audioPaused = false;
    }

    const t = v.currentTime * 1000;
    if (state.lastT != null && (t < state.lastT - 1500 || t > state.lastT + 3000)) {
      resync();
      return;
    }
    state.lastT = t;

    while (state.nextIdx < state.cues.length) {
      const idx = state.nextIdx;
      const seg = state.cues[idx];
      const pre = prerollMs(idx);
      if (seg.start * 1000 > t + Math.max(LEAD_MS, pre)) break;
      if (seg._skip) {
        state.nextIdx++;
        continue;
      }
      const why = blocker(idx);
      if (why) {
        hold(why);
        return;
      }
      if (!seg.tr) {
        state.nextIdx++;
        continue;
      }
      if (seg.start * 1000 - pre > t) break;
      state.nextIdx++;
      state.queue.push(idx);
    }
    if (!state.speaking) speakNext();
  }

  function bindVideoEvents() {
    const v = getVideoEl();
    if (!v || v === state.boundVideo) return;
    state.boundVideo = v;
    v.addEventListener("seeking", resync);
    state.baseRate = state.targetRate = state.seenRate = v.playbackRate || 1;
  }

  window.__ytDubSetEnabled = function (on, duckVol) {
    state.enabled = !!on;
    if (typeof duckVol === "number") state.duckVol = duckVol;
    if (state.enabled) {
      bindVideoEvents();
      state.failedVideo = "";
      state.tooFast = false;
      state.fitRun = 0;
      state.volume = getVideoEl()?.volume ?? 1;
      status("Озвучка увімкнена…");
      if (!state.timer) state.timer = setInterval(tick, 250);
      if (!state.controlTimer) state.controlTimer = setInterval(controlStep, 50);
      tick();
    } else {
      status("Озвучка вимкнена");
      const wasResume = state.holding && state.holdResume;
      cancelSpeech();
      if (state.timer) clearInterval(state.timer);
      if (state.controlTimer) clearInterval(state.controlTimer);
      state.timer = null;
      state.controlTimer = null;
      const v = getVideoEl();
      if (v) {
        try { v.volume = 1; v.playbackRate = state.baseRate; } catch (e) {}
        if (wasResume) v.play().catch(() => {});
      }
      showSub("");
    }
  };
})();

