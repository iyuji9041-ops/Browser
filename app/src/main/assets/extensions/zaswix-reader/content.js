(function () {
  if (window.__zaswixPageToolsInitialized) {
    return;
  }
  window.__zaswixPageToolsInitialized = true;

  const DARK_STYLE_ID = "zaswix-dark-reader-style";
  const READER_OVERLAY_ID = "zaswix-reading-mode-overlay";
  const READER_STYLE_ID = "zaswix-reading-mode-style";

  let darkReaderEnabled = false;
  let readingModeEnabled = false;

  const DARK_CSS = `
    html[data-zaswix-dark="1"] {
      filter: invert(0.92) hue-rotate(180deg) !important;
      background-color: #111113 !important;
      color-scheme: dark !important;
    }
    html[data-zaswix-dark="1"] img,
    html[data-zaswix-dark="1"] video,
    html[data-zaswix-dark="1"] picture,
    html[data-zaswix-dark="1"] canvas,
    html[data-zaswix-dark="1"] iframe,
    html[data-zaswix-dark="1"] [style*="background-image"] {
      filter: invert(1) hue-rotate(180deg) !important;
    }
    html[data-zaswix-dark="1"] [data-zaswix-reader-overlay="1"] {
      filter: invert(1) hue-rotate(180deg) !important;
    }
  `;

  const READER_CSS = `
    #${READER_OVERLAY_ID} {
      position: fixed !important;
      inset: 0 !important;
      z-index: 2147483646 !important;
      background: #0E0E10 !important;
      color: #ECECF0 !important;
      overflow-y: auto !important;
      -webkit-overflow-scrolling: touch !important;
      padding: 28px 20px 110px 20px !important;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif !important;
      line-height: 1.75 !important;
      font-size: 18px !important;
      box-sizing: border-box !important;
    }
    #${READER_OVERLAY_ID} .zaswix-reader-inner {
      max-width: 660px !important;
      margin: 0 auto !important;
    }
    #${READER_OVERLAY_ID} .zaswix-reader-meta {
      font-size: 12px !important;
      letter-spacing: 0.06em !important;
      text-transform: uppercase !important;
      color: #8E8E98 !important;
      margin-bottom: 10px !important;
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace !important;
    }
    #${READER_OVERLAY_ID} h1.zaswix-reader-title {
      font-size: 28px !important;
      line-height: 1.25 !important;
      font-weight: 700 !important;
      color: #F4F4F7 !important;
      margin: 0 0 24px 0 !important;
      padding-bottom: 16px !important;
      border-bottom: 1px solid #2A2A32 !important;
    }
    #${READER_OVERLAY_ID} h2,
    #${READER_OVERLAY_ID} h3,
    #${READER_OVERLAY_ID} h4 {
      color: #F2F2F5 !important;
      margin-top: 28px !important;
      margin-bottom: 12px !important;
      line-height: 1.35 !important;
    }
    #${READER_OVERLAY_ID} p {
      margin: 0 0 18px 0 !important;
      color: #DCDCE2 !important;
    }
    #${READER_OVERLAY_ID} a {
      color: #FFFFFF !important;
      text-decoration: underline !important;
      text-underline-offset: 3px !important;
    }
    #${READER_OVERLAY_ID} img {
      max-width: 100% !important;
      height: auto !important;
      border-radius: 10px !important;
      margin: 18px 0 !important;
      display: block !important;
    }
    #${READER_OVERLAY_ID} blockquote {
      margin: 20px 0 !important;
      padding: 4px 0 4px 16px !important;
      border-left: 2px solid #52525B !important;
      color: #B4B4BC !important;
    }
    #${READER_OVERLAY_ID} pre,
    #${READER_OVERLAY_ID} code {
      background: #1A1A1E !important;
      color: #ECECF0 !important;
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace !important;
      font-size: 14px !important;
      border-radius: 6px !important;
    }
    #${READER_OVERLAY_ID} pre {
      padding: 14px !important;
      overflow-x: auto !important;
      border: 1px solid #2D2D34 !important;
    }
    #${READER_OVERLAY_ID} code {
      padding: 2px 6px !important;
    }
    #${READER_OVERLAY_ID} ul,
    #${READER_OVERLAY_ID} ol {
      padding-left: 22px !important;
      margin: 0 0 18px 0 !important;
    }
    #${READER_OVERLAY_ID} li {
      margin-bottom: 8px !important;
      color: #DCDCE2 !important;
    }
  `;

  function isPageAlreadyDark() {
    try {
      const target = document.body || document.documentElement;
      if (!target) return false;
      const bg = window.getComputedStyle(target).backgroundColor;
      const match = bg && bg.match(/rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?\)/);
      if (!match) return false;
      const alpha = match[4] !== undefined ? parseFloat(match[4]) : 1;
      if (alpha === 0) return false;
      const r = parseInt(match[1], 10);
      const g = parseInt(match[2], 10);
      const b = parseInt(match[3], 10);
      const luminance = (0.299 * r + 0.587 * g + 0.114 * b) / 255;
      return luminance < 0.32;
    } catch (_) {
      return false;
    }
  }

  function applyDarkReader(enabled) {
    darkReaderEnabled = !!enabled;
    const root = document.documentElement;
    if (!root) return;

    if (!darkReaderEnabled) {
      root.removeAttribute("data-zaswix-dark");
      const existing = document.getElementById(DARK_STYLE_ID);
      if (existing) existing.remove();
      return;
    }

    if (document.readyState !== "loading" && isPageAlreadyDark()) {
      root.removeAttribute("data-zaswix-dark");
      return;
    }

    let styleEl = document.getElementById(DARK_STYLE_ID);
    if (!styleEl) {
      styleEl = document.createElement("style");
      styleEl.id = DARK_STYLE_ID;
      styleEl.textContent = DARK_CSS;
      (document.head || root).appendChild(styleEl);
    }
    root.setAttribute("data-zaswix-dark", "1");
  }

  function findBestContentNode() {
    const directCandidates = [
      document.querySelector("article"),
      document.querySelector("main"),
      document.querySelector('[role="main"]'),
      document.querySelector(".article-content, .post-content, .entry-content, #content, #main-content"),
    ].filter(Boolean);

    for (const candidate of directCandidates) {
      if ((candidate.innerText || "").trim().length > 220) {
        return candidate;
      }
    }

    const blocks = Array.from(document.querySelectorAll("div, section, article, main"));
    let bestNode = document.body;
    let bestScore = 0;

    for (const el of blocks) {
      const paragraphs = el.querySelectorAll("p");
      if (paragraphs.length === 0) continue;
      let textLen = 0;
      for (const p of paragraphs) {
        textLen += (p.innerText || "").trim().length;
      }
      if (paragraphs.length < 2 && textLen < 240) continue;
      const penalty = el.querySelectorAll("nav, footer, aside, form").length * 120;
      const score = textLen - penalty;
      if (score > bestScore) {
        bestScore = score;
        bestNode = el;
      }
    }
    return bestNode || document.body;
  }

  function buildSanitizedReaderFragment(sourceNode) {
    const clone = sourceNode.cloneNode(true);
    const removeSelectors = [
      "script",
      "style",
      "noscript",
      "iframe",
      "nav",
      "header",
      "footer",
      "aside",
      "form",
      "button",
      "input",
      "select",
      "textarea",
      "[role='navigation']",
      "[role='banner']",
      "[role='complementary']",
      "[aria-hidden='true']",
      ".ad",
      ".ads",
      ".advertisement",
      ".sidebar",
      ".comments",
      ".share",
      ".newsletter",
    ];
    clone.querySelectorAll(removeSelectors.join(",")).forEach((n) => n.remove());

    clone.querySelectorAll("*").forEach((el) => {
      el.removeAttribute("style");
      el.removeAttribute("class");
      el.removeAttribute("width");
      el.removeAttribute("height");
      for (const attr of Array.from(el.attributes)) {
        if (attr.name.toLowerCase().startsWith("on")) {
          el.removeAttribute(attr.name);
        }
      }
    });

    return clone;
  }

  function applyReaderMode(enabled) {
    readingModeEnabled = !!enabled;
    const existingOverlay = document.getElementById(READER_OVERLAY_ID);
    const existingStyle = document.getElementById(READER_STYLE_ID);

    if (!readingModeEnabled) {
      if (existingOverlay) existingOverlay.remove();
      if (existingStyle) existingStyle.remove();
      if (document.documentElement) {
        document.documentElement.style.overflow = "";
      }
      return;
    }

    if (!document.body) return;

    if (!existingStyle) {
      const styleEl = document.createElement("style");
      styleEl.id = READER_STYLE_ID;
      styleEl.textContent = READER_CSS;
      (document.head || document.documentElement).appendChild(styleEl);
    }

    if (existingOverlay) {
      existingOverlay.remove();
    }

    const overlay = document.createElement("div");
    overlay.id = READER_OVERLAY_ID;
    overlay.setAttribute("data-zaswix-reader-overlay", "1");

    const inner = document.createElement("div");
    inner.className = "zaswix-reader-inner";

    const meta = document.createElement("div");
    meta.className = "zaswix-reader-meta";
    meta.textContent = "READING MODE  |  " + (window.location.hostname || "");
    inner.appendChild(meta);

    const h1 = document.createElement("h1");
    h1.className = "zaswix-reader-title";
    const firstH1 = document.querySelector("h1");
    h1.textContent = (firstH1 && firstH1.innerText.trim()) || document.title || window.location.hostname;
    inner.appendChild(h1);

    const sourceNode = findBestContentNode();
    const cleaned = buildSanitizedReaderFragment(sourceNode);
    inner.appendChild(cleaned);

    overlay.appendChild(inner);
    document.body.appendChild(overlay);
    document.documentElement.style.overflow = "hidden";
  }

  function isPageReadable() {
    if (!document.body) return false;
    const scheme = (window.location && window.location.protocol || "").toLowerCase();
    if (scheme !== "http:" && scheme !== "https:") return false;
    const ct = (document.contentType || "").toLowerCase();
    if (ct.startsWith("image/") || ct.startsWith("video/") || ct.startsWith("audio/") || ct === "application/pdf") {
      return false;
    }
    const candidate = findBestContentNode();
    if (!candidate) return false;
    const text = (candidate.innerText || "").trim();
    if (text.length < 280) return false;
    const paragraphs = candidate.querySelectorAll("p");
    let meaningfulParagraphs = 0;
    for (const p of paragraphs) {
      if ((p.innerText || "").trim().length >= 35) {
        meaningfulParagraphs++;
        if (meaningfulParagraphs >= 2) return true;
      }
    }
    if (candidate.tagName === "ARTICLE" || candidate.tagName === "MAIN" || candidate.getAttribute("role") === "main") {
      return text.length >= 320;
    }
    return text.length >= 650;
  }

  let nativePort = null;
  let lastReportedReadable = null;
  let readabilityDebounceTimer = null;

  function reportReadability(force) {
    if (!nativePort) return;
    const nextReadable = isPageReadable();
    if (!force && nextReadable === lastReportedReadable) return;
    lastReportedReadable = nextReadable;
    try {
      nativePort.postMessage({ type: "READABILITY", readable: nextReadable });
    } catch (_) {
      // Ignore disconnected port
    }
  }

  function scheduleReadabilityCheck() {
    if (readabilityDebounceTimer) clearTimeout(readabilityDebounceTimer);
    readabilityDebounceTimer = setTimeout(() => {
      reportReadability(false);
    }, 450);
  }

  function setupDynamicReadabilityObservers() {
    if (typeof MutationObserver === "function") {
      const target = document.body || document.documentElement;
      if (target) {
        const observer = new MutationObserver(() => {
          if (!readingModeEnabled) {
            scheduleReadabilityCheck();
          }
        });
        observer.observe(target, { childList: true, subtree: true });
      }
    }
    window.addEventListener("popstate", () => {
      lastReportedReadable = null;
      scheduleReadabilityCheck();
    });
    window.addEventListener("hashchange", () => {
      lastReportedReadable = null;
      scheduleReadabilityCheck();
    });
  }

  document.addEventListener("DOMContentLoaded", () => {
    if (darkReaderEnabled) {
      applyDarkReader(true);
    }
    if (readingModeEnabled) {
      applyReaderMode(true);
    }
    setupDynamicReadabilityObservers();
    reportReadability(true);
    setTimeout(() => reportReadability(false), 500);
    setTimeout(() => reportReadability(false), 1600);
  });

  window.addEventListener("load", () => {
    reportReadability(false);
  });

  try {
    nativePort = browser.runtime.connectNative("zaswix_page_tools");
    nativePort.onMessage.addListener((message) => {
      if (!message || typeof message !== "object") return;
      if (message.type === "APPLY_STATE") {
        applyDarkReader(Boolean(message.darkReader));
        applyReaderMode(Boolean(message.readingMode));
      } else if (message.type === "SET_DARK_READER") {
        applyDarkReader(Boolean(message.enabled));
      } else if (message.type === "SET_READER_MODE") {
        applyReaderMode(Boolean(message.enabled));
      }
    });
    nativePort.postMessage({ type: "READY" });
    reportReadability(true);
  } catch (_) {
    // Native messaging unavailable on restricted internal documents such as about:blank
  }
})();
