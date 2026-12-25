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
    timer: null,
    loadingVideo: "",
    duckVol: 0.2,
    lastTrError: "",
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

  function extractCaptionTracks() {
    try {
      const pr = window.ytInitialPlayerResponse;
      const tracks = pr?.captions?.playerCaptionsTracklistRenderer?.captionTracks;
      if (Array.isArray(tracks) && tracks.length) return tracks;
    } catch (e) {}
    try {
      const scripts = document.querySelectorAll("script");
      for (const s of scripts) {
        const txt = s.textContent || "";
        const m = txt.match(/"captionTracks"\s*:\s*(\[.*?\])/);
        if (m) {
          const parsed = JSON.parse(m[1]);
          if (Array.isArray(parsed) && parsed.length) return parsed;
        }
      }
    } catch (e) {}
    return [];
  }

  async function fetchCaptionsJson3(track) {
    const sep = track.baseUrl.includes("?") ? "&" : "?";
    const url = track.baseUrl + sep + "fmt=json3";
    const res = await fetch(url, { credentials: "include" });
    if (!res.ok) throw new Error("Subtitles HTTP " + res.status);
    const data = await res.json();
    const events = Array.isArray(data.events) ? data.events : [];
    const cues = [];
    for (const ev of events) {
      if (!ev.segs) continue;
      const text = ev.segs.map((x) => x.utf8 || "").join("").replace(/\s+/g, " ").trim();
      if (!text) continue;
      const start = (ev.tStartMs || 0) / 1000;
      const dur = Math.max(0.8, (ev.dDurationMs || 2500) / 1000);
      cues.push({ start, end: start + dur, orig: text, tr: "" });
    }
    // Merge very short adjacent chunks into readable phrases
    const merged = [];
    for (const c of cues) {
      const prev = merged[merged.length - 1];
      if (prev && prev.orig.length < 70 && (c.start - prev.end) < 0.7 && (c.end - prev.start) < 6.5) {
        prev.orig = (prev.orig + " " + c.orig).trim();
        prev.end = c.end;
      } else {
        merged.push({ ...c });
      }
    }
    return merged;
  }

  async function loadAndTranslate(videoId) {
    if (state.loadingVideo === videoId) return;
    state.loadingVideo = videoId;
    state.videoId = videoId;
    state.cues = [];
    state.audioCache = {};
    state.inFlightTts = {};
    state.lastIdx = -1;
    showSub("");
    status("Шукаю субтитри...");

    const tracks = extractCaptionTracks();
    if (!tracks.length) {
      status("Субтитри не знайдено на сторінці");
      state.loadingVideo = "";
      return;
    }

    const pref = tracks.find((t) => !t.kind) || tracks[0];
    let cues;
    try {
      cues = await fetchCaptionsJson3(pref);
    } catch (e) {
      status("Помилка субтитрів: " + e.message);
      state.loadingVideo = "";
      return;
    }
    if (!cues.length) {
      status("Субтитри порожні");
      state.loadingVideo = "";
      return;
    }
    state.cues = cues;
    status("Знайдено " + cues.length + " фраз. Перекладаю...");

    // Translate in batches of 12 via native bridge
    const batchSize = 12;
    for (let i = 0; i < cues.length; i += batchSize) {
      if (state.videoId !== videoId || !state.enabled) break;
      const slice = cues.slice(i, i + batchSize).map((c, idx) => ({ i: i + idx, t: c.orig }));
      try {
        const raw = await new Promise((resolve) => {
          window.__ytDubTrCb = resolve;
          AndroidBridge.translateBatch(JSON.stringify(slice), "__ytDubTrCb");
        });
        const resp = JSON.parse(raw);
        if (resp.error) {
          status("Помилка перекладу: " + resp.error);
          state.lastTrError = resp.error;
          break;
        }
        for (const item of resp.items || []) {
          if (state.cues[item.i] && typeof item.t === "string") {
            state.cues[item.i].tr = item.t;
          }
        }
        status("Перекладено " + Math.min(i + batchSize, cues.length) + "/" + cues.length);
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
      return;
    }
    if (vid !== state.videoId && vid !== state.loadingVideo) {
      loadAndTranslate(vid);
      return;
    }
    const v = getVideoEl();
    if (!v || !state.cues.length) return;

    const t = v.currentTime || 0;
    const idx = state.cues.findIndex((c) => t >= c.start - 0.15 && t <= c.end + 0.15);
    if (idx === -1) {
      v.volume = 1.0;
      return;
    }

    // Prefetch current and next 2 cues
    requestTts(idx);
    requestTts(idx + 1);
    requestTts(idx + 2);

    const cue = state.cues[idx];
    showSub(cue.tr || cue.orig);

    if (idx !== state.lastIdx && !v.paused) {
      if (state.audioCache[idx]) {
        state.lastIdx = idx;
        v.volume = state.duckVol;
        AndroidBridge.playCachedTts(state.videoId + "_" + idx);
      }
    }
  }

  window.__ytDubSetEnabled = function (on, duckVol) {
    state.enabled = !!on;
    if (typeof duckVol === "number") state.duckVol = duckVol;
    if (state.enabled) {
      status("Озвучка увімкнена");
      if (!state.timer) state.timer = setInterval(tick, 350);
      tick();
    } else {
      status("Озвучка вимкнена");
      showSub("");
      try { AndroidBridge.stopAudio(); } catch (e) {}
      const v = getVideoEl();
      if (v) v.volume = 1.0;
    }
  };
})();
