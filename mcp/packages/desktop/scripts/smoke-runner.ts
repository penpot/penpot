import assert from "node:assert/strict";
import { createServer } from "node:http";
import { spawn } from "node:child_process";
import { app, BrowserWindow, dialog } from "electron";
import { join } from "node:path";

// Native smoke test: run the production entry without an inspector, against a
// fixture implementing only the public host API. No real account is touched.
const reports: any[] = [];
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
window.snapshot = {version:1, authentication:"checking", application:"ready",
 mcp:{status:"disconnected",sessionId:null},workspace:{status:"none",fileId:null,fileName:null}};
const listeners = new Set();
window.penpotHost = {getStatus:()=>structuredClone(snapshot),
 subscribe: cb => {listeners.add(cb); cb(structuredClone(snapshot)); return ()=>listeners.delete(cb);}};
window.changeStatus = auth => {snapshot.authentication=auth; listeners.forEach(cb=>cb(structuredClone(snapshot)));};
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
    const penpotUrl = `http://localhost:${port}/?mcp=local`;
    const statusUrl = `http://localhost:${port}/desktop/status`;
    const entry = join(__dirname, "main.cjs");
    process.argv.push("--penpot-url", penpotUrl, "--status-url", statusUrl, "--status-token", "first");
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
    assert.equal(window.isVisible(), false);
    await page('changeStatus("login-required")');
    await waitFor(
        () => reports.some((item) => item.report.tabs[0]?.status?.authentication === "login-required"),
        "Login-required status was not delivered"
    );
    assert.equal(window.isVisible(), true);
    await page('changeStatus("authenticated")');
    assert.equal(await page("savedClosure()"), 1);
    window.close();
    assert.equal(window.isVisible(), false);
    const ticks = await page("ticks");
    await new Promise((resolve) => setTimeout(resolve, 600));
    assert.ok((await page("ticks")) > ticks);
    const args = [
        entry,
        "--user-data-dir=" + app.getPath("userData"),
        "--penpot-url",
        penpotUrl,
        "--status-url",
        statusUrl,
        "--status-token",
        "second",
    ];
    if (app.commandLine.hasSwitch("no-sandbox")) {
        args.push("--no-sandbox");
    }
    const reattach = spawn(process.execPath, args, { stdio: "inherit" });
    const exitCode = await new Promise((resolve, reject) => {
        reattach.once("exit", resolve);
        reattach.once("error", reject);
    });
    assert.equal(exitCode, 0);
    await waitFor(() => reports.some((item) => item.token === "Bearer second"), "Server reattachment failed");
    assert.equal(await page("savedClosure()"), 2);
    assert.equal(window.isVisible(), false);
    console.log(
        "PASS: URL activation, pre-login status, login reveal, close-to-tray, hidden timers, server reattachment and persistent closure."
    );
}

setTimeout(() => {
    console.error("Native smoke test timed out");
    app.exit(1);
}, 40000);
void run().then(
    () => app.exit(0),
    (error) => {
        console.error(error, JSON.stringify(reports));
        console.error(
            BrowserWindow.getAllWindows().map((w) => w.contentView.children.map((v: any) => v.webContents?.getURL()))
        );
        app.exit(1);
    }
);
