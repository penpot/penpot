import { TAB_STRIP_HEIGHT, type TabStripBridge } from "./TabStrip";

declare global {
    interface Window {
        penpotDesktopTabs: TabStripBridge;
    }
}

// The shell contains no editor state: selection merely changes the visible native view.
document.documentElement.style.setProperty("--tab-strip-height", `${TAB_STRIP_HEIGHT}px`);
const list = document.getElementById("tabs")!;
const empty = document.getElementById("empty")!;
const create = document.getElementById("new-tab") as HTMLButtonElement;
let activeId: string | undefined;
create.addEventListener("click", () => window.penpotDesktopTabs.create());
window.penpotDesktopTabs.subscribe((state) => {
    const scrollLeft = list.scrollLeft;
    const focused = document.activeElement as HTMLElement | null;
    const focusedId = focused?.closest<HTMLElement>("[data-tab-id]")?.dataset.tabId;
    const focusedAction = focused?.dataset.action;
    list.replaceChildren(
        ...state.tabs.map((tab) => {
            const item = document.createElement("div");
            item.className = tab.active ? "tab active" : "tab";
            item.dataset.tabId = tab.id;
            const select = document.createElement("button");
            select.type = "button";
            select.className = "select-tab";
            select.dataset.action = "select";
            select.textContent = tab.title;
            select.title = tab.title;
            select.setAttribute("role", "tab");
            select.setAttribute("aria-selected", String(tab.active));
            select.addEventListener("click", () => window.penpotDesktopTabs.select(tab.id));
            const close = document.createElement("button");
            close.type = "button";
            close.className = "close-tab";
            close.dataset.action = "close";
            close.textContent = "×";
            close.title = `Close ${tab.title}`;
            close.setAttribute("aria-label", close.title);
            close.addEventListener("click", () => window.penpotDesktopTabs.close(tab.id));
            item.append(select, close);
            return item;
        })
    );
    list.scrollLeft = scrollLeft;
    const nextActiveId = state.tabs.find((tab) => tab.active)?.id;
    if (activeId !== nextActiveId) {
        list.querySelector(".active")?.scrollIntoView({ block: "nearest", inline: "nearest" });
        activeId = nextActiveId;
    }
    empty.hidden = state.tabs.length > 0;
    create.disabled = !state.canCreate;
    // Status changes must not discard keyboard focus or reset the horizontal scroll position.
    if (focusedId && focusedAction) {
        const item = Array.from(list.children).find((item) => (item as HTMLElement).dataset.tabId === focusedId);
        item?.querySelector<HTMLButtonElement>(`[data-action="${focusedAction}"]`)?.focus({ preventScroll: true });
    }
});
