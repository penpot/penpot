import { contextBridge, ipcRenderer } from "electron";
import type { TabStripBridge, TabStripState } from "./TabStrip";

/** Only the local tab strip receives native tab commands; Penpot pages use another preload. */
const bridge: TabStripBridge = {
    subscribe(listener) {
        const receive = (_event: Electron.IpcRendererEvent, state: TabStripState) => listener(state);
        ipcRenderer.on("penpot-desktop:tabs", receive);
        ipcRenderer.send("penpot-desktop:tabs-ready");
        return () => ipcRenderer.removeListener("penpot-desktop:tabs", receive);
    },
    select: (id) => ipcRenderer.send("penpot-desktop:select-tab", id),
    close: (id) => ipcRenderer.send("penpot-desktop:close-tab", id),
    create: () => ipcRenderer.send("penpot-desktop:new-tab"),
};
contextBridge.exposeInMainWorld("penpotDesktopTabs", bridge);
