/*
 * Chromium before 158 creates `Temporal` on its first read, with the
 * prototypes of the context that reads it. When that is another context,
 * such as the user scripts world of a browser extension, SES rejects the
 * object and plugins cannot start. SES reads the global when it loads, so
 * this has to run before it.
 */
(function () {
  const temporal = globalThis.Temporal;
  if (
    temporal != null &&
    Object.getPrototypeOf(temporal) !== Object.prototype
  ) {
    Reflect.deleteProperty(globalThis, "Temporal");
  }
})();
