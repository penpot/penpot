import { ipcRenderer } from "electron";

/**
 * Isolated-world adapter only. The page exposes penpotHost; it receives no Node
 * APIs or native commands. Main-world subscriptions forward plain status here.
 */
window.addEventListener("message", (event) => {
    if (event.source === window && event.origin === location.origin && event.data?.type === "penpot-desktop:status") {
        ipcRenderer.send("penpot-desktop:status", event.data.status);
    }
});
