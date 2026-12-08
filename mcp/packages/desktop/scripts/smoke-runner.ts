import assert from "node:assert/strict";
import { createServer } from "node:http";
import { createHash } from "node:crypto";
import { spawn } from "node:child_process";
import { app, BrowserWindow, dialog } from "electron";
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
        "--penpot-url",
        penpotUrl,
        "--mcp-websocket-url",
        webSocketUrl,
        "--status-url",
        statusUrl,
        "--status-token",
        "first",
        "--open-request-id",
        "initial"
    );
    dialog.showMessageBox = async () => ({ response: 0, checkboxChecked: false });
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
    assert.equal(await page('sessionStorage.getItem("activation")'), "local");
    assert.equal(window.isVisible(), true);
    await page('changeStatus("login-required")');
    await waitFor(
        () => reports.some((item) => item.report.tabs[0]?.status?.authentication === "login-required"),
        "Login-required status was not delivered"
    );
    assert.equal(window.isVisible(), true);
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
    assert.equal(window.isDestroyed(), false);
    // Xvfb without a window manager cannot iconify; it must still never hide the window.
    assert.ok(window.isMinimized() || window.isVisible());
    const ticks = await page("ticks");
    await new Promise((resolve) => setTimeout(resolve, 600));
    assert.ok((await page("ticks")) > ticks);
    const args = [
        entry,
        "--user-data-dir=" + app.getPath("userData"),
        "--penpot-url",
        penpotUrl,
        "--mcp-websocket-url",
        webSocketUrl,
        "--status-url",
        statusUrl,
        "--status-token",
        "second",
    ];
    if (app.commandLine.hasSwitch("no-sandbox")) {
        args.push("--no-sandbox");
    }
    const invoke = async (id?: string, manual = false) => {
        const command = manual
            ? [
                  entry,
                  "--user-data-dir=" + app.getPath("userData"),
                  "--mcp-websocket-url",
                  webSocketUrl,
                  ...(app.commandLine.hasSwitch("no-sandbox") ? ["--no-sandbox"] : []),
              ]
            : [...args, ...(id ? ["--open-request-id", id] : [])];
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
    await invoke();
    await waitFor(() => reports.some((item) => item.token === "Bearer second"), "Server reattachment failed");
    assert.equal(await page("savedClosure()"), 2);
    assert.ok(window.isMinimized() || window.isVisible());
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
    console.log(
        "PASS: explicit tab creation, immediate login failure, retry after login, separate sessions, discoverable window, background timers, callback reattachment and persistent closures."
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
