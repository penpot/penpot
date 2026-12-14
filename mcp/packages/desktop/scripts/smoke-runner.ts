import assert from "node:assert/strict";
import { createServer } from "node:http";
import { createHash } from "node:crypto";
import { spawn } from "node:child_process";
import { app, BrowserWindow, dialog, Menu } from "electron";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";

// Native smoke test: run the production entry without an inspector, against a
// fixture implementing only the public host API. No real account is touched.
const reports: any[] = [];
const childProcesses = new Set<ReturnType<typeof spawn>>();
function finish(code: number): void {
    for (const child of childProcesses) {
        child.kill();
    }
    app.exit(code);
}
const appEvents: string[] = [];
const consoleInfo = console.info;
console.info = (...values: unknown[]) => {
    for (const value of values) {
        if (typeof value === "string" && value.startsWith('{"time":')) {
            appEvents.push(JSON.parse(value).event);
        }
    }
    consoleInfo(...values);
};
// A real socket on a separate ephemeral port exercises the native connection policy.
const socketServer = createServer();
socketServer.on("upgrade", (request, socket) => {
    const accept = createHash("sha1")
        .update(request.headers["sec-websocket-key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
        .digest("base64");
    socket.write(
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " +
            accept +
            "\r\n\r\n"
    );
    socket.on("error", () => {});
});
const server = createServer((request, response) => {
    if (request.url === "/desktop/status") {
        let body = "";
        request.on("data", (chunk) => {
            body += chunk;
        });
        request.on("end", () => {
            reports.push({ token: request.headers.authorization, report: JSON.parse(body) });
            response.writeHead(204).end();
        });
        return;
    }
    response.writeHead(200, {
        "content-type": "text/html",
        "content-security-policy": "default-src 'self'; script-src 'unsafe-inline'; connect-src 'self'",
    });
    response.end(`<!doctype html><title>Host fixture</title><h1>Host fixture</h1><script>
sessionStorage.setItem("activation", new URL(location.href).searchParams.get("mcp"));
window.snapshot = {version:1, authentication:localStorage.getItem("signed-in") ? "authenticated" : "checking", application:"ready",
 mcp:{status:"disconnected",sessionId:null},workspace:{status:"none",fileId:null,fileName:null}};
const listeners = new Set();
const connect = () => {
 const socket = new WebSocket(new URL(location.href).searchParams.get("mcp-ws"));
 socket.onopen = () => {snapshot.mcp = {status:"connected", sessionId:crypto.randomUUID()}; listeners.forEach(cb=>cb(structuredClone(snapshot)));};
};
if (snapshot.authentication === "authenticated") connect();
window.penpotHost = {getStatus:()=>structuredClone(snapshot),
 subscribe: cb => {listeners.add(cb); cb(structuredClone(snapshot)); return ()=>listeners.delete(cb);}};
window.changeStatus = auth => {snapshot.authentication=auth;
 if (auth === "authenticated") {localStorage.setItem("signed-in","yes"); connect();}
 listeners.forEach(cb=>cb(structuredClone(snapshot)));};
window.savedClosure = (()=>{let count=0; return ()=>++count;})();
window.ticks = 0; setInterval(()=>window.ticks++,100);
dispatchEvent(new Event("penpot-host-ready"));
</script>`);
});

async function waitFor(predicate: () => boolean, message: string) {
    const deadline = Date.now() + 15000;
    while (!predicate()) {
        if (Date.now() > deadline) {
            throw new Error(message);
        }
        await new Promise((resolve) => setTimeout(resolve, 50));
    }
}

async function run() {
    await new Promise<void>((resolve) => server.listen(0, "localhost", resolve));
    const port = (server.address() as any).port;
    await new Promise<void>((resolve) => socketServer.listen(0, "localhost", resolve));
    const webSocketUrl = `ws://localhost:${(socketServer.address() as any).port}`;
    const penpotUrl = `http://localhost:${port}/?mcp=local`;
    const statusUrl = `http://localhost:${port}/desktop/status`;
    const entry = join(__dirname, "main.cjs");
    process.argv.push(
        "--",
        "--penpot-url",
        penpotUrl,
        "--mcp-websocket-url",
        webSocketUrl,
        "--status-url",
        statusUrl,
        "--status-token",
        "first"
    );
    const initialMode = process.env.PENPOT_DESKTOP_SMOKE_INITIAL_MODE ?? "startup";
    const initialToolRequest = initialMode.endsWith("tool");
    const trayPreference = initialMode.startsWith("tray");
    mkdirSync(app.getPath("userData"), { recursive: true });
    const settingsPath = join(app.getPath("userData"), "settings.json");
    if (trayPreference) {
        writeFileSync(settingsPath, JSON.stringify({ startInTray: true }));
    }
    if (initialToolRequest) {
        process.argv.push("--open-request-id", "initial");
    }
    let closeChoice = 0;
    let unsavedChoice = 0;
    let unsavedPrompts = 0;
    dialog.showMessageBox = async () => ({ response: closeChoice, checkboxChecked: false });
    dialog.showMessageBoxSync = () => {
        unsavedPrompts++;
        return unsavedChoice;
    };
    // Show startup failures in the test log instead of waiting for a modal dialog.
    dialog.showErrorBox = (title, message) => {
        throw new Error(title + ": " + message);
    };
    app.on("web-contents-created", (_event, contents) => {
        contents.on("console-message", (_event, level, message) => console.log("Page:", level, message));
        contents.on("preload-error", (_event, path, error) => console.error("Preload:", path, error));
    });
    require(entry);
    console.log("Loaded native app");
    await app.whenReady();
    await waitFor(
        () => reports.some((item) => item.report.tabs[0]?.status?.authentication === "checking"),
        "Initial host status was not delivered"
    );
    const window = BrowserWindow.getAllWindows()[0];
    const contents = (window.contentView.children[0] as any).webContents;
    const page = (code: string) => contents.executeJavaScript(code);
    // Native switches must precede the app-argument delimiter, including on Windows.
    const nativeArgs = [
        entry,
        "--user-data-dir=" + app.getPath("userData"),
        ...(app.commandLine.hasSwitch("no-sandbox") ? ["--no-sandbox"] : []),
        "--",
    ];
    const args = [
        ...nativeArgs,
        "--penpot-url",
        penpotUrl,
        "--mcp-websocket-url",
        webSocketUrl,
        "--status-url",
        statusUrl,
    ];
    const invoke = async (id?: string, manual = false, token = "second") => {
        const command = manual
            ? [...nativeArgs, "--mcp-websocket-url", webSocketUrl]
            : [...args, "--status-token", token, ...(id ? ["--open-request-id", id] : [])];
        const child = spawn(process.execPath, command, {
            stdio: "inherit",
        });
        childProcesses.add(child);
        child.once("exit", () => childProcesses.delete(child));
        const exitCode = await new Promise((resolve, reject) => {
            child.once("exit", resolve);
            child.once("error", reject);
        });
        assert.equal(exitCode, 0);
    };
    assert.equal(await page('sessionStorage.getItem("activation")'), "local");
    const traySupported = process.platform === "win32" || process.platform === "darwin";
    const expectedHidden = trayPreference && traySupported;
    const assertClosedWindowVisibility = () => {
        assert.equal(window.isDestroyed(), false);
        if (traySupported) {
            assert.equal(window.isVisible(), false);
            if (app.dock) {
                assert.equal(app.dock.isVisible(), false);
            }
        } else {
            // Xvfb without a window manager cannot iconify; fallback must not hide the window.
            assert.ok(window.isMinimized() || window.isVisible());
        }
    };
    assert.equal(window.isVisible(), !expectedHidden);
    if (expectedHidden && app.dock) {
        assert.equal(app.dock.isVisible(), false);
    }
    const preference = Menu.getApplicationMenu()!.items[0].submenu!.items.find(
        (item) => item.label === "Start in tray (if supported)"
    )!;
    assert.equal(preference.checked, trayPreference);
    preference.click();
    assert.equal(JSON.parse(readFileSync(settingsPath, "utf8")).startInTray, !trayPreference);
    assert.equal(window.isVisible(), !expectedHidden, "Changing startup preference must not change current visibility");
    await page('changeStatus("login-required")');
    await waitFor(
        () => reports.some((item) => item.report.tabs[0]?.status?.authentication === "login-required"),
        "Login-required status was not delivered"
    );
    assert.equal(window.isVisible(), true);
    if (app.dock) {
        await waitFor(() => app.dock.isVisible(), "Login prompt did not restore the Dock icon");
    }
    assert.equal(window.contentView.children.length, 1);
    if (trayPreference) {
        assert.equal(JSON.parse(readFileSync(settingsPath, "utf8")).startInTray, false);
        assert.equal(await page("savedClosure()"), 1);
        window.close();
        assertClosedWindowVisibility();
        assert.equal(await page("savedClosure()"), 2);
        await invoke(undefined, true);
        assert.equal(window.isVisible(), true);
        if (app.dock) {
            await waitFor(() => app.dock.isVisible(), "Reopening did not restore the Dock icon");
        }
        assert.equal(await page("savedClosure()"), 3);
        console.log("Tray startup, login reveal and close/reopen smoke passed");
        finish(0);
        return;
    }
    if (!initialToolRequest) {
        assert.equal(
            reports.some((item) => item.report.requests?.length),
            false,
            "Server startup must not create an agent request"
        );
        await invoke("initial", false, "first");
        assert.equal(
            window.contentView.children.length,
            1,
            "A tool request with missing login must reuse the visible login prompt"
        );
    }
    await waitFor(
        () =>
            reports.some((item) =>
                item.report.requests?.some((r: any) => r.id === "initial" && r.error?.startsWith("login_required"))
            ),
        "Missing login did not fail the request"
    );
    await page('changeStatus("authenticated")');
    assert.equal(await page("savedClosure()"), 1);
    window.close();
    assertClosedWindowVisibility();
    const ticks = await page("ticks");
    await new Promise((resolve) => setTimeout(resolve, 600));
    assert.ok((await page("ticks")) > ticks);
    const visibilityBeforeRestart = { visible: window.isVisible(), minimized: window.isMinimized() };
    const showsBeforeRestart = appEvents.filter((event) => event === "window-shown").length;
    await invoke();
    assert.deepEqual({ visible: window.isVisible(), minimized: window.isMinimized() }, visibilityBeforeRestart);
    assert.equal(appEvents.filter((event) => event === "window-shown").length, showsBeforeRestart);
    await waitFor(() => reports.some((item) => item.token === "Bearer second"), "Server reattachment failed");
    assert.equal(await page("savedClosure()"), 2);
    assertClosedWindowVisibility();
    assert.equal(window.contentView.children.length, 1);
    assert.equal(
        reports.some((item) => item.report.requests?.some((r: any) => r.id === "initial" && r.sessionId)),
        false
    );
    await invoke("second-tab");
    await invoke("third-tab");
    const result = (id: string) => reports.flatMap((item) => item.report.requests ?? []).find((r) => r.id === id);
    await waitFor(
        () => !!result("second-tab")?.sessionId && !!result("third-tab")?.sessionId,
        "New tabs did not report separate sessions"
    );
    assert.notEqual(result("second-tab").sessionId, result("third-tab").sessionId);
    assert.equal(window.contentView.children.length, 3);
    await invoke(undefined, true);
    assert.equal(window.isVisible(), true);
    await page('changeStatus("checking")');
    await waitFor(
        () =>
            reports.some(
                (item) => item.token === "Bearer second" && item.report.tabs[0]?.status?.authentication === "checking"
            ),
        "Manual reopen replaced the server callback"
    );
    assert.ok(appEvents.includes("process-started"));
    assert.ok(appEvents.includes("authentication-changed"));
    assert.ok(appEvents.includes("mcp-connection-changed"));
    assert.ok(appEvents.includes("received-instance-handoff"));
    assert.equal(await page("savedClosure()"), 3);
    assert.ok(window.isMinimized() || window.isVisible());
    const shell = (code: string) => window.webContents.executeJavaScript(code);
    const stripCount = () => shell('document.querySelectorAll(".tab").length');
    // Rendering, selection and closing go through the real local UI and its restricted IPC bridge.
    assert.equal(await page("typeof window.penpotDesktopTabs"), "undefined");
    await waitFor(() => !window.webContents.isLoading(), "Tab strip did not load");
    assert.equal(await stripCount(), 3);
    const firstView = window.contentView.children[0] as any;
    const thirdView = window.contentView.children[2] as any;
    const thirdContents = thirdView.webContents;
    const resizeListeners = window.listenerCount("resize");
    await shell('document.querySelectorAll(".select-tab")[0].click()');
    await waitFor(() => firstView.getVisible(), "Tab click did not select the first editor");
    assert.equal(thirdView.getVisible(), false);
    assert.equal(firstView.getBounds().y, 44);
    await page('snapshot.workspace.fileName = "Example <design>"; changeStatus("checking")');
    await waitFor(() => appEvents.includes("host-api-attached"), "Status unavailable");
    // A round trip through status is asynchronous, so wait on the shell's observed title.
    await new Promise<void>((resolve, reject) => {
        const deadline = Date.now() + 3000;
        const poll = async () => {
            if (await shell('document.querySelector(".select-tab").textContent === "Example <design>"')) {
                resolve();
            } else if (Date.now() > deadline) {
                reject(new Error("File name did not reach the tab strip"));
            } else {
                setTimeout(() => void poll().catch(reject), 30);
            }
        };
        void poll().catch(reject);
    });
    writeFileSync(join(__dirname, "tab-strip-smoke.png"), (await window.capturePage()).toPNG());
    await shell('document.querySelectorAll(".close-tab")[2].click()');
    await new Promise((resolve) => setTimeout(resolve, 100));
    assert.equal(window.contentView.children.length, 3, "Cancel must preserve the tab");
    closeChoice = 1;
    await shell('document.querySelectorAll(".close-tab")[2].click()');
    await waitFor(() => window.contentView.children.length === 2, "Close button did not remove the tab");
    assert.equal(thirdContents.isDestroyed(), true);
    assert.equal(window.listenerCount("resize"), resizeListeners - 1);
    assert.equal(firstView.getVisible(), true, "Closing a background tab must preserve selection");
    assert.equal(await page("savedClosure()"), 4);
    await waitFor(() => reports.at(-1)?.report.tabs.length === 2, "Closed tab remained in native status");
    await shell('document.querySelectorAll(".select-tab")[1].click()');
    const secondView = window.contentView.children[1] as any;
    await waitFor(() => secondView.getVisible(), "Second tab was not selected");
    const second = secondView.webContents;
    await second.executeJavaScript("window.onbeforeunload = () => false; undefined");
    await shell('document.querySelectorAll(".close-tab")[1].click()');
    await waitFor(() => unsavedPrompts === 1, "Closing did not honour beforeunload");
    assert.equal(second.isDestroyed(), false);
    unsavedChoice = 1;
    await shell('document.querySelectorAll(".close-tab")[1].click()');
    await waitFor(() => second.isDestroyed(), "Confirmed unsaved-work close failed");
    assert.equal(firstView.getVisible(), true, "Closing the active tab must select its neighbour");
    const closeMenu = Menu.getApplicationMenu()!
        .items.find((item) => item.label === "Tabs")!
        .submenu!.items.find((item) => item.label === "Close tab")!;
    assert.equal(closeMenu.accelerator, "CmdOrCtrl+W");
    closeMenu.click();
    await waitFor(() => window.contentView.children.length === 0, "Closing the last tab failed");
    assert.equal(window.isDestroyed(), false);
    assert.equal(window.listenerCount("resize"), resizeListeners - 3);
    await waitFor(() => reports.at(-1)?.report.tabs.length === 0, "Empty app status was not delivered");
    assert.equal(await shell('document.getElementById("empty").hidden'), false);
    await invoke();
    assert.equal(window.contentView.children.length, 0, "Server restart must preserve an intentionally empty app");
    await shell('document.getElementById("new-tab").click()');
    await waitFor(() => window.contentView.children.length === 1, "New-tab button did not work after closing all tabs");
    await waitFor(
        () => reports.at(-1)?.report.tabs[0]?.status?.mcp.status === "connected",
        "New user tab did not connect"
    );
    await invoke("after-close");
    await waitFor(() => !!result("after-close")?.sessionId, "Agent could not open a tab after closing others");
    assert.equal(window.contentView.children.length, 2);
    console.log(
        "PASS: explicit tab creation, login retry, persistent closures, visible tab strip, selection, cancel/close, unsaved-work protection, empty app and tab recreation."
    );
}

setTimeout(() => {
    console.error("Native smoke test timed out");
    finish(1);
}, 40000);
void run().then(
    () => finish(0),
    (error) => {
        console.error(error, JSON.stringify(reports));
        console.error(
            BrowserWindow.getAllWindows().map((w) => w.contentView.children.map((v: any) => v.webContents?.getURL()))
        );
        finish(1);
    }
);
