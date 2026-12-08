import assert from "node:assert/strict";
import test from "node:test";
import { DesktopOpenTabTool } from "./DesktopOpenTabTool";
import { PenpotMcpServer } from "../PenpotMcpServer";
import { RollbackNotices } from "../RollbackNotices";

for (const desktop of [false, true]) {
    test(`desktop tools are registered only in desktop mode (enabled=${desktop})`, () => {
        // Exercise tool registration without binding the prototype's fixed WebSocket port.
        const server = {
            desktopApp: desktop ? {} : undefined,
            isFileSystemAccessEnabled: () => false,
            isDevEnv: () => false,
            isMultiUserMode: () => false,
            logger: { info: () => {} },
        };
        const register = (
            PenpotMcpServer.prototype as unknown as {
                initTools(this: typeof server): Array<{ name: string }>;
            }
        ).initTools;
        const names = register.call(server).map((tool) => tool.name);
        assert.equal(names.includes("desktop_open_tab"), desktop);
        assert.equal(names.includes("desktop_status"), desktop);
        assert.equal(names.includes("execute_code"), true);
    });
}

test("desktop_open_tab returns the connection ID and propagates login errors through the tool handler", async () => {
    let loginRequired = false;
    const server = {
        port: 4401,
        pluginBridge: {
            rollbackNotices: new RollbackNotices(),
            getUserConnections: (token: null) => {
                assert.equal(token, null);
                return { get: (id: string) => (id === "session" ? {} : undefined) };
            },
        },
        desktopApp: {
            openTab: async (port: number, ready: (id: string) => boolean) => {
                assert.equal(port, 4401);
                assert.equal(ready("session"), true);
                assert.equal(ready("missing"), false);
                if (loginRequired) {
                    throw new Error("login_required: Ask the user to log in and confirm when finished.");
                }
                return { sessionId: "session" };
            },
        },
    } as unknown as PenpotMcpServer;
    const tool = new DesktopOpenTabTool(server);
    const success = await tool.execute({});
    assert.equal(success.isError, undefined);
    assert.equal(success.content[0].type, "text");
    assert.equal(success.content[0].text, '{"sessionId":"session"}');
    loginRequired = true;
    const response = await tool.execute({});
    assert.equal(response.isError, true);
    assert.match(JSON.stringify(response.content), /login_required/);
});
