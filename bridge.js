(() => {
  const android = window.AndroidBridge;
  const desktop = window.chrome?.webview;
  const listeners = new Set();
  const emit = message => listeners.forEach(fn => fn(message));
  if (android) window.__hubEmit = emit;
  else desktop.addEventListener('message', event => emit(event.data));
  window.hubBridge = Object.freeze({
    platform: android ? 'android' : 'desktop',
    post(message) {
      if (android) android.post(String(message));
      else desktop.postMessage(message);
    },
    onMessage(handler) {
      listeners.add(handler);
      return () => listeners.delete(handler);
    }
  });
})();
