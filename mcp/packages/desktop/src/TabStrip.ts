/** Native shell state; contains labels and IDs, never document data or credentials. */
export interface TabStripState {
    tabs: Array<{ id: string; title: string; active: boolean }>;
    canCreate: boolean;
}

/** Fixed native chrome height, shared with the hosted view's bounds. */
export const TAB_STRIP_HEIGHT = 44;

export interface TabStripBridge {
    subscribe(listener: (state: TabStripState) => void): () => void;
    select(id: string): void;
    close(id: string): void;
    create(): void;
}
