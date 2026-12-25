(function () {
  if (window.__ytDubVoxtralLoaded) return;
  window.__ytDubVoxtralLoaded = true;

  const state = {
    enabled: false,
    videoId: "",
    cues: [],        // [{start, end, orig, tr}]
    audioCache: {},  // index -> true (cached natively)
    inFlightTts: {}, // index -> true
    lastIdx: -1,
    silencedIdx: -1,
    wasPlaying: false,
    timer: null,
    loadingVideo: "",
    failedVideo: "",
    failedAt: 0,
    duckVol: 0.2,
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
      const pr = window.ytInitialPlayerResponse;
      const tracks = pr?.captions?.playerCaptionsTracklistRenderer?.captionTracks;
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
    const events = Array.isArray(data.events) ? data.events : [];
    const out = [];
    for (const ev of events) {
      if (!ev.segs) continue;
      const text = ev.segs.map((x) => x.utf8 || "").join("").replace(/\s+/g, " ").trim();
      if (!text) continue;
      const start = (ev.tStartMs || 0) / 1000;
      const dur = Math.max(0.8, (ev.dDurationMs || 2500) / 1000);
      out.push({ start, end: start + dur, orig: text });
    }
    return out;
  }

  async function loadAndTranslate(videoId) {
    if (state.loadingVideo === videoId) return;
    state.loadingVideo = videoId;
    state.videoId = videoId;
    state.cues = [];
    state.audioCache = {};
    state.inFlightTts = {};
    state.lastIdx = -1;
    state.silencedIdx = -1;
    state.wasPlaying = false;
    state.failedVideo = "";
    showSub("");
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
      state.videoId = "";
      state.failedVideo = videoId;
      state.failedAt = Date.now();
      status("Субтитри не отримано: " + (lastErr || "порожньо"));
      return;
    }

    state.cues = mergeCues(rawCues);
    status("2/3 Знайдено " + state.cues.length + " фраз. Шлю в OpenRouter...");

    const batchSize = 12;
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
          if (state.cues[item.i] && typeof item.t === "string") {
            state.cues[item.i].tr = item.t;
          }
        }
        status("3/3 Перекладено " + Math.min(i + batchSize, state.cues.length) + "/" + state.cues.length);
      } catch (e) {
        status("Помилка JSON перекладу: " + e.message);
        break;
      }
    }
    state.loadingVideo = "";
  }

  function requestTts(idx) {
    if (state.audioCache[idx] || state.inFlightTts[idx]) return;
    const cue = state.cues[idx];
    if (!cue || !cue.tr) return;
    state.inFlightTts[idx] = true;
    const key = state.videoId + "_" + idx;
    const cbName = "__ytDubTtsCb_" + idx;
    window[cbName] = function (res) {
      delete state.inFlightTts[idx];
      delete window[cbName];
      if (res === "OK") {
        state.audioCache[idx] = true;
      } else {
        status("TTS помилка: " + res);
      }
    };
    AndroidBridge.synthesizeTts(key, cue.tr, cbName);
  }

  function tick() {
    if (!state.enabled) return;
    const vid = getVideoId();
    if (!vid) {
      showSub("");
      status("Відкрий відео на YouTube");
      return;
    }
    if (vid !== state.videoId && vid !== state.loadingVideo) {
      if (state.failedVideo === vid && (Date.now() - state.failedAt) < 10000) return;
      loadAndTranslate(vid);
      return;
    }
    const v = getVideoEl();
    if (!v || !state.cues.length) return;

    const t = v.currentTime || 0;
    const idx = state.cues.findIndex((c) => t >= c.start - 0.15 && t <= c.end + 0.15);
    if (idx === -1) {
      if (state.wasPlaying || state.lastIdx !== -1) {
        try { AndroidBridge.stopAudio(); } catch (e) {}
        state.lastIdx = -1;
        state.silencedIdx = -1;
        state.wasPlaying = false;
      }
      v.volume = 1.0;
      return;
    }

    if (v.paused) {
      if (state.wasPlaying) {
        try { AndroidBridge.stopAudio(); } catch (e) {}
        state.lastIdx = -1;
        state.silencedIdx = -1;
        state.wasPlaying = false;
        v.volume = 1.0;
      }
      return;
    }
    state.wasPlaying = true;

    // Keep a deep rolling queue: generation latency then no longer starts at
    // the same moment as the subtitle. Six native workers drain this window.
    const TTS_LOOKAHEAD = 10;
    for (let k = 0; k < TTS_LOOKAHEAD && idx + k < state.cues.length; k++) {
      requestTts(idx + k);
    }

    const cue = state.cues[idx];
    showSub(cue.tr || cue.orig);

    if (idx !== state.lastIdx) {
      if (state.audioCache[idx]) {
        state.lastIdx = idx;
        state.silencedIdx = -1;
        v.volume = state.duckVol;
        AndroidBridge.playCachedTts(state.videoId + "_" + idx);
      } else if (state.silencedIdx !== idx) {
        // Never let the previous sentence continue under the next subtitle.
        state.silencedIdx = idx;
        try { AndroidBridge.stopAudio(); } catch (e) {}
        v.volume = 1.0;
      }
    }
  }

  window.__ytDubSetEnabled = function (on, duckVol) {
    state.enabled = !!on;
    if (typeof duckVol === "number") state.duckVol = duckVol;
    if (state.enabled) {
      state.failedVideo = "";
      state.lastIdx = -1;
      state.silencedIdx = -1;
      state.wasPlaying = false;
      status("Озвучка увімкнена...");
      if (!state.timer) state.timer = setInterval(tick, 250);
      tick();
    } else {
      status("Озвучка вимкнена");
      showSub("");
      state.lastIdx = -1;
      state.silencedIdx = -1;
      state.wasPlaying = false;
      try { AndroidBridge.stopAudio(); } catch (e) {}
      const v = getVideoEl();
      if (v) v.volume = 1.0;
    }
  };
})();
