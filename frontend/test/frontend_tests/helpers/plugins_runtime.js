let initializeHandler;

export function setInitializeHandler(handler) {
  initializeHandler = handler;
}

export function initPluginsRuntime(contextBuilder, config) {
  initializeHandler?.(contextBuilder, config);
}

export function getPluginsRuntimeError() {
  return null;
}

export function isPluginError() {
  return false;
}
