export function validateBuildId(id) {
  if (
    typeof id !== "string" ||
    id === "worker" ||
    !/^[A-Za-z0-9][A-Za-z0-9._-]*$/.test(id)
  ) {
    throw new Error("Invalid build identifier");
  }
  return id;
}

export function versionPlaygroundHtml(html, id) {
  validateBuildId(id);
  return html
    .replaceAll("/js/render-wasm.js", `../js/${id}/render-wasm.js`)
    .replaceAll("./js/lib.js", `../js/${id}/wasm-playground/lib.js`);
}

export function assetPaths(id, versioned) {
  if (!versioned) {
    return {
      publicJs: "./js",
      outputJs: "resources/public/js",
      workerAsset: "/js/worker",
    };
  }
  validateBuildId(id);
  const prefix = `js/${id}`;
  return {
    publicJs: `./${prefix}`,
    outputJs: `resources/public/${prefix}`,
    workerAsset: `/${prefix}/worker`,
  };
}

export function shadowEnvironment(env) {
  const versioned = env.PENPOT_VERSIONED_ASSETS === "true";
  if (!versioned) {
    throw new Error(
      "Release builds require PENPOT_VERSIONED_ASSETS=true and VERSION_TAG",
    );
  }
  const paths = assetPaths(env.VERSION_TAG, versioned);
  const expected = {
    PENPOT_MAIN_OUTPUT_DIR: paths.outputJs,
    PENPOT_WORKER_OUTPUT_DIR: `${paths.outputJs}/worker`,
    PENPOT_WORKER_ASSET_PATH: paths.workerAsset,
  };
  for (const [key, value] of Object.entries(expected)) {
    if (env[key] && env[key] !== value) {
      throw new Error(`${key} does not match the release asset path`);
    }
  }
  return { ...env, ...expected };
}

export function assetManifest(id, versioned) {
  const { publicJs } = assetPaths(id, versioned);
  const suffix = versioned ? "" : `?version=${id}`;
  return {
    app_main: `${publicJs}/main.js`,
    render_main: `${publicJs}/render.js`,
    rasterizer_main: `${publicJs}/rasterizer.js`,
    event_callbacks: `${publicJs}/event-callbacks.js${suffix}`,
    config: `./js/config.js?version=${id}`,
    config_render: `./js/config-render.js?version=${id}`,
    polyfills: `${publicJs}/polyfills.js${suffix}`,
    libs: `${publicJs}/libs.js${suffix}`,
    default_translations: `${publicJs}/translation.en.js${suffix}`,
    importmap: JSON.stringify({
      imports: Object.fromEntries(
        versioned
          ? []
          : [
              "shared",
              "main",
              "render",
              "render-wasm",
              "rasterizer",
              "main-dashboard",
              "main-auth",
              "main-viewer",
              "main-settings",
              "main-workspace",
              "util-highlight",
            ].map((name) => [
              `./js/${name}.js`,
              `./js/${name}.js?version=${id}`,
            ]),
      ),
    }),
  };
}
