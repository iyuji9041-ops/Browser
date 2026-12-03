(function () {
  if (window.__zaswixMediaDetectorInitialized) {
    return;
  }
  window.__zaswixMediaDetectorInitialized = true;

  const MEDIA_EXT_REGEX = /\.(mp4|webm|m4v|mov|mp3|m4a|aac|ogg|opus|flac|wav|m3u8|mpd)$/i;
  const AUDIO_EXT_REGEX = /\.(mp3|m4a|aac|ogg|opus|flac|wav)$/i;
  const HLS_EXT_REGEX = /\.m3u8$/i;
  const DASH_EXT_REGEX = /\.mpd$/i;

  const INITIAL_RETRY_DELAY_MS = 2000;
  const MAX_RETRY_DELAY_MS = 30000;

  let port = null;
  let retryDelayMs = INITIAL_RETRY_DELAY_MS;
  let retryTimerId = null;

  function scheduleReconnect() {
    if (retryTimerId !== null) {
      return;
    }
    const delay = retryDelayMs;
    retryDelayMs = Math.min(retryDelayMs * 2, MAX_RETRY_DELAY_MS);
    retryTimerId = setTimeout(() => {
      retryTimerId = null;
      connectBridge();
    }, delay);
  }

  function connectBridge() {
    if (retryTimerId !== null) {
      clearTimeout(retryTimerId);
      retryTimerId = null;
    }
    if (port !== null) {
      return;
    }
    try {
      const nextPort = browser.runtime.connectNative("zaswix_media");
      port = nextPort;
      retryDelayMs = INITIAL_RETRY_DELAY_MS;
      nextPort.onDisconnect.addListener(() => {
        if (port === nextPort) {
          port = null;
        }
        scheduleReconnect();
      });
    } catch (_) {
      port = null;
      scheduleReconnect();
    }
  }

  connectBridge();

  const drmElements = new WeakSet();
  const playingElements = new WeakSet();
  const sentByUrl = new Map();
  let playbackStartedInFrame = false;

  function resolveHttpUrl(raw) {
    if (!raw || typeof raw !== "string") return null;
    const trimmed = raw.trim();
    if (!trimmed) return null;
    const lower = trimmed.toLowerCase();
    // Never capture ephemeral MSE blob: streams or inline data: URIs.
    if (lower.startsWith("blob:") || lower.startsWith("data:") || lower.startsWith("javascript:")) {
      return null;
    }
    try {
      const resolved = new URL(trimmed, document.baseURI || window.location.href);
      if (resolved.protocol !== "http:" && resolved.protocol !== "https:") {
        return null;
      }
      return resolved.href;
    } catch (_) {
      return null;
    }
  }

  function inferKind(url, tagName) {
    try {
      const path = new URL(url).pathname || "";
      if (HLS_EXT_REGEX.test(path)) return "hls";
      if (DASH_EXT_REGEX.test(path)) return "dash";
      if (AUDIO_EXT_REGEX.test(path)) return "audio";
    } catch (_) {
      // Fallback below
    }
    if (tagName === "audio") return "audio";
    return "video";
  }

  function getPageUrl() {
    if (window === window.top) {
      return window.location.href || "";
    }
    return document.referrer || window.location.href || "";
  }

  function emitMedia(payload) {
    if (!port || !payload.url) return;
    const prev = sentByUrl.get(payload.url);
    if (
      prev &&
      prev.drm === payload.drm &&
      prev.playbackStarted === payload.playbackStarted &&
      (prev.duration > 0 || payload.duration <= 0)
    ) {
      return;
    }
    sentByUrl.set(payload.url, {
      drm: payload.drm,
      playbackStarted: payload.playbackStarted,
      duration: payload.duration,
    });
    try {
      port.postMessage(payload);
    } catch (_) {
      // Port disconnected during teardown; schedule a reconnect for subsequent media events.
      port = null;
      scheduleReconnect();
    }
  }

  function resolveElementTitle(el, fallbackUrl) {
    const raw =
      (el && (el.getAttribute("title") || el.getAttribute("aria-label"))) ||
      document.title ||
      "";
    const cleaned = String(raw).trim();
    if (cleaned) return cleaned;
    try {
      const seg = new URL(fallbackUrl).pathname.split("/").filter(Boolean).pop();
      return seg || fallbackUrl;
    } catch (_) {
      return fallbackUrl;
    }
  }

  function inspectMediaElement(el) {
    if (!el || !el.tagName) return;
    const tag = el.tagName.toLowerCase();
    const isMediaTag = tag === "video" || tag === "audio";
    const isSourceTag = tag === "source";
    if (!isMediaTag && !isSourceTag) return;

    const parentMedia = isSourceTag ? el.closest("video, audio") : el;
    const mediaOwner = parentMedia || el;
    const ownerTag = mediaOwner.tagName ? mediaOwner.tagName.toLowerCase() : tag;

    const hasEme = Boolean(
      (mediaOwner && (mediaOwner.mediaKeys || drmElements.has(mediaOwner))) ||
      drmElements.has(el)
    );
    const isPlaying = Boolean(
      playbackStartedInFrame ||
      (mediaOwner && (playingElements.has(mediaOwner) || (!mediaOwner.paused && !mediaOwner.ended && mediaOwner.currentTime > 0)))
    );

    const rawDuration = mediaOwner && typeof mediaOwner.duration === "number"
      ? mediaOwner.duration
      : -1;
    const duration = Number.isFinite(rawDuration) && rawDuration > 0 ? rawDuration : -1;
    const rawPoster = mediaOwner && mediaOwner.getAttribute
      ? (mediaOwner.poster || mediaOwner.getAttribute("poster") || "")
      : "";
    const poster = resolveHttpUrl(rawPoster) || "";

    const rawCandidates = [
      el.currentSrc,
      el.src,
      el.getAttribute && el.getAttribute("src"),
      mediaOwner && mediaOwner !== el ? mediaOwner.currentSrc : null,
      mediaOwner && mediaOwner !== el ? mediaOwner.src : null,
    ];

    let hasBlobSource = false;
    for (const candidate of rawCandidates) {
      if (candidate && typeof candidate === "string" && candidate.trim().toLowerCase().startsWith("blob:")) {
        hasBlobSource = true;
        continue;
      }
      const resolvedUrl = resolveHttpUrl(candidate);
      if (!resolvedUrl) continue;
      emitMedia({
        type: "media",
        url: resolvedUrl,
        kind: inferKind(resolvedUrl, ownerTag),
        title: resolveElementTitle(mediaOwner, resolvedUrl),
        poster,
        pageUrl: getPageUrl(),
        frameUrl: window.location.href || "",
        duration,
        drm: hasEme,
        playbackStarted: isPlaying,
      });
    }

    // YouTube and most modern streaming players attach a blob: MSE stream to <video>.
    // Report the page URL as an extractor-capable ytdlp candidate (while still marking EME DRM as blocked).
    if (hasBlobSource) {
      const pageUrl = resolveHttpUrl(getPageUrl());
      if (pageUrl) {
        const docTitle = String(document.title || "").replace(/\s*-\s*YouTube$/i, "").trim();
        emitMedia({
          type: "media",
          url: pageUrl,
          kind: "ytdlp",
          title: docTitle || resolveElementTitle(mediaOwner, pageUrl),
          poster,
          pageUrl,
          frameUrl: window.location.href || "",
          duration,
          drm: hasEme,
          playbackStarted: isPlaying,
        });
      }
    }
  }

  function scanSubtree(root) {
    if (!root) return;
    if (root.nodeType === 1) {
      inspectMediaElement(root);
      if (root.querySelectorAll) {
        root.querySelectorAll("video, audio, source").forEach(inspectMediaElement);
      }
    } else if (root.querySelectorAll) {
      root.querySelectorAll("video, audio, source").forEach(inspectMediaElement);
    }
  }

  function inspectResourceEntry(entry) {
    if (!entry || !entry.name) return;
    const resolvedUrl = resolveHttpUrl(entry.name);
    if (!resolvedUrl) return;
    let pathname = "";
    try {
      pathname = new URL(resolvedUrl).pathname || "";
    } catch (_) {
      return;
    }
    if (!MEDIA_EXT_REGEX.test(pathname)) return;

    emitMedia({
      type: "media",
      url: resolvedUrl,
      kind: inferKind(resolvedUrl, "video"),
      title: resolveElementTitle(null, resolvedUrl),
      poster: "",
      pageUrl: getPageUrl(),
      frameUrl: window.location.href || "",
      duration: -1,
      drm: false,
      playbackStarted: playbackStartedInFrame,
    });
  }

  // Capture EME encrypted events before elements are even attached or played.
  document.addEventListener(
    "encrypted",
    (event) => {
      if (event && event.target) {
        drmElements.add(event.target);
        inspectMediaElement(event.target);
      }
    },
    true
  );

  document.addEventListener(
    "loadedmetadata",
    (event) => {
      if (event && event.target) {
        inspectMediaElement(event.target);
      }
    },
    true
  );

  document.addEventListener(
    "play",
    (event) => {
      playbackStartedInFrame = true;
      if (event && event.target) {
        playingElements.add(event.target);
        inspectMediaElement(event.target);
      }
      if (port) {
        try {
          port.postMessage({
            type: "playback_started",
            pageUrl: getPageUrl(),
            frameUrl: window.location.href || "",
          });
        } catch (_) {
          port = null;
          scheduleReconnect();
        }
      }
    },
    true
  );

  if (typeof PerformanceObserver !== "undefined") {
    try {
      const perfObserver = new PerformanceObserver((list) => {
        for (const entry of list.getEntries()) {
          inspectResourceEntry(entry);
        }
      });
      perfObserver.observe({ entryTypes: ["resource"] });
    } catch (_) {}
  }

  try {
    if (window.performance && typeof window.performance.getEntriesByType === "function") {
      window.performance.getEntriesByType("resource").forEach(inspectResourceEntry);
    }
  } catch (_) {}

  const mutationObserver = new MutationObserver((mutations) => {
    for (const mutation of mutations) {
      if (mutation.type === "attributes") {
        inspectMediaElement(mutation.target);
      } else if (mutation.addedNodes) {
        mutation.addedNodes.forEach(scanSubtree);
      }
    }
  });

  function startObservers() {
    const root = document.documentElement || document;
    if (root) {
      scanSubtree(document);
      try {
        mutationObserver.observe(root, {
          childList: true,
          subtree: true,
          attributes: true,
          attributeFilter: ["src", "poster"],
        });
      } catch (_) {}
    }
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", startObservers, { once: true });
  } else {
    startObservers();
  }

  // Re-scan after YouTube / SPA route transitions update the active video and document title.
  const rescanAfterSpaNav = () => {
    setTimeout(() => {
      try {
        scanSubtree(document);
      } catch (_) {}
    }, 350);
  };
  window.addEventListener("yt-navigate-finish", rescanAfterSpaNav, true);
  window.addEventListener("popstate", rescanAfterSpaNav, true);
})();
