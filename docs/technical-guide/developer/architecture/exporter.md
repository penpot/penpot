---
title: Exporter app
desc: Learn about self-hosting, configuration, architecture (backend, frontend), data model, and development environment. See Penpot's technical guide.
---

# Exporter app

The exporter is a ClojureScript/Node worker that renders asset export jobs to bitmap, SVG and PDF. It uses Playwright with headless Chromium or a render-wasm worker, depending on the export. The browser path loads the frontend render page; the WASM path renders without a browser. The exporter has no HTTP server of its own.

The frontend submits server-side asset exports to the backend and watches job progress over the websocket. The backend dispatches jobs through a Redis queue. The exporter claims each job through the backend management API, creates a service session for render reads, reports progress and uploads the result to the backend. The backend stores the job and its result. With render-wasm active, supported asset formats can instead render locally in the browser; binfile exports run as backend jobs.

## Exporter structure

Exporter source resides under <code class="language-text">exporter/src/exporter</code> in the main repository.

@startuml Exporter
!include https://raw.githubusercontent.com/plantuml-stdlib/C4-PlantUML/master/C4_Container.puml
HIDE_STEREOTYPE()

Container(frontend_app, "Frontend app", "React / ClojureScript", "Submits and watches jobs")
Container(backend, "Backend", "Clojure", "Dispatches and stores jobs")
Container(queue, "Queue", "Redis", "Delivers job notifications")
Container(exporter, "Exporter", "ClojureScript / Node", "Claims and renders jobs")
Container(browser, "Headless browser", "Chromium / Playwright", "Renders browser exports")
Container(wasm, "Render worker", "WASM", "Renders headless WASM exports")

Rel(frontend_app, backend, "Submits and watches jobs")
Rel(backend, queue, "Dispatches notifications")
Rel(exporter, queue, "Pops notifications")
Rel(exporter, backend, "Claims, reports and settles jobs")
Rel(exporter, browser, "Controls")
Rel(exporter, wasm, "Runs")
Rel(browser, frontend_app, "Loads render page")

@enduml

```text
exporter/src/exporter/
  consumer/
  renderer/
  wasm/
  browser.cljs
  config.cljs
  consumer.cljs
  main.cljs
  renderer.cljs
```

## Exporter namespaces

* **main** starts and stops the worker, pools and other services.
* **consumer** polls the queue, claims jobs, reports progress and settles them through the management API.
* **renderer** validates and dispatches render tasks to the browser and WASM paths.
* **browser** manages Chromium instances through Playwright.
* **wasm** manages render workers and the browser-free render pipeline.
* **config** reads and validates process configuration.

See the [exporter README](https://github.com/penpot/penpot/tree/develop/exporter#readme) for configuration and the job lifecycle.
