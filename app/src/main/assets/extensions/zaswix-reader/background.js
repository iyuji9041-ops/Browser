(function () {
  let port = null;

  function connectBridge() {
    try {
      port = browser.runtime.connectNative("zaswix_cookies");
      port.onMessage.addListener(async (message) => {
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
          port.postMessage({
            requestId,
            cookie: cookieHeader,
          });
        } catch (_) {
          port.postMessage({
            requestId,
            cookie: "",
          });
        }
      });
      port.onDisconnect.addListener(() => {
        port = null;
      });
    } catch (_) {
      port = null;
    }
  }

  connectBridge();
})();
