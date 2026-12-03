(function () {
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
      const nextPort = browser.runtime.connectNative("zaswix_cookies");
      port = nextPort;
      retryDelayMs = INITIAL_RETRY_DELAY_MS;

      nextPort.onMessage.addListener(async (message) => {
        if (!message || message.type !== "GET_COOKIES" || !message.url) {
          return;
        }
        const requestId = message.requestId || "";
        try {
          const query = { url: message.url };
          if (typeof message.isPrivate === "boolean") {
            query.storeId = message.isPrivate ? "firefox-private" : "firefox-default";
          }
          const cookies = await browser.cookies.getAll(query);
          const cookieHeader = Array.isArray(cookies)
            ? cookies
                .filter((c) => c && c.name)
                .map((c) => `${c.name}=${c.value || ""}`)
                .join("; ")
            : "";
          nextPort.postMessage({
            requestId,
            cookie: cookieHeader,
          });
        } catch (_) {
          try {
            nextPort.postMessage({
              requestId,
              cookie: "",
            });
          } catch (_) {}
        }
      });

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
})();
