---
title: Penpot MCP server
order: 1
desc: Installing and using the Penpot MCP server with any AI agent or LLM you trust.
eleventyNavigation:
  key: MCP Server
  order: 6
---

<div class="main-illus">
  <img src="/img/home-mcp-server.webp" alt="Penpot MCP server" border="0">
</div>


# Penpot MCP server

Installing and using the Penpot MCP server with any AI agent or LLM you trust.

## What you can do with Penpot MCP server

Penpot MCP server connects an MCP-compatible AI client to your Penpot files. Once connected, an AI agent can interact with the design in natural language and help with both design and development tasks.

Penpot MCP enables **multi-directional workflows** between design and code. Because your agent can read and modify your Penpot file structure (components, styles, tokens, pages, layers, etc.), you can automate both creative and “maintenance” work.

<iframe
  title="Quick demo: Penpot MCP server in action"
  width="100%"
  height="480"
  src="https://www.youtube.com/embed/7V01SKVG6PQ?rel=0"
  loading="lazy"
  allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share"
  referrerpolicy="strict-origin-when-cross-origin"
  allowfullscreen>
</iframe>

### Common use cases

#### Design tasks

* **Create spacing/typography/color tokens** and apply them consistently.
* **Generate variants** (and keep component sets tidy as they grow).
* **Rename layers** to match a naming scheme (or audit naming consistency).
* **Organize components** and file structure (pages, groups, libraries).
* **Audit a design system** for consistency/redundancy (styles, components, usage).
* **Apply broad visual changes** (for example, palette updates) across a file.
* **Create new screens** based on an existing design system (design-to-design).

#### Developer tasks

* **Extract layout structure** and key UI metadata from a page.
* **Generate HTML/CSS** (semantic and modular) from a design (design-to-code).
* **Inspect tokens** and styles to translate them into code variables.
* **Export assets** (for example, only icons used in a file).
* **Map components to code** by aligning names/identifiers and documenting rules.
* **Update frontend styles** based on design changes (and sync back when needed).
* **Prototype interactions** and validate design-to-code translation quality.

Watch more applications in the **[Penpot MCP video playlist](https://www.youtube.com/watch?v=CfvcgMQEmLk&list=PLgcCPfOv5v57SKMuw1NmS0-lkAXevpn10)**.

## How Penpot MCP works

### Architecture and data flow

There are three key pieces:

* **MCP server**: a service that exposes tools to your AI client. It receives requests from the client and forwards them to Penpot.
* **MCP plugin in Penpot**: a plugin that runs inside Penpot and connects your open file to the MCP server. It allows the server to access that file and its pages.
* **MCP client**: the tool where you write prompts (Cursor, Claude Code, Copilot-style tools, etc.). It connects to the MCP server using a server URL and an MCP key. In remote MCP, the client can get the key by asking you to sign in to Penpot, or you can add it to the URL yourself. The local setup uses your active Penpot session instead.

![How the AI client, Penpot MCP server, plugin, and design file connect](/img/mcp/mcp-flow.webp)

### Basic concepts 

Some important concepts for users:
* **Integrations page**: MCP is configured under **Your account → Integrations → MCP Server**. Here you enable or disable MCP, get the server URL and manage the MCP key.
* **MCP key**: a personal, non-recoverable token that authenticates your AI client with the MCP server. Only one key can exist per user at a time. This is used by the remote MCP setup. Clients connected through Penpot sign-in use this same key.
* **MCP session**: a connection from a Penpot tab to the MCP server, identified by a short session ID derived from the tab's user session. Several tabs can connect independently, including tabs showing the same file.
* **Current page**: the page open in the selected session. Switching browser focus to another tab does not change which session the agent uses.

### Working with multiple files

Connect the tabs you want to use:

* **Remote MCP**: choose **MCP → Connect** in the dashboard header or a file's toolbar. Use **Disconnect** in the same place to disconnect that tab.
* **Local MCP**: run the plugin in each file and connect it to your local server. Each plugin connection has its own session ID.
* Connecting or disconnecting one tab does not disconnect the others.
* A connected tab stays connected while navigating between the dashboard and files. Its session ID stays the same; requests operate on the currently open file.

Choose a session for your agent:

* With exactly one connected session, the server selects it automatically when the agent does not specify a session ID.
* With several connected sessions, the server lists them and asks the agent to have you select one. The agent then passes that session ID with its requests.
* You can also give the agent an ID directly. For remote MCP, open the toolbar's **MCP** menu and choose **Copy session ID**. For local MCP, use **Copy** beside the session ID in the plugin window.
* For example: "Use Penpot session `o37vgcqsvt` and list the pages in that file."

### Tools and capabilities

The Penpot MCP server exposes tools for reading and writing to design files. For the most part you won't need to use them directly—your AI agent will handle the tool calls based on your prompts.

Current tools in **local MCP**:

* `execute_code`
* `high_level_overview`
* `penpot_api_info`
* `export_shape`
* `import_image`
* `submit_feedback`, only when the server has `PENPOT_MCP_BACKEND_URI` set (see the [configuration guide](/technical-guide/configuration/#mcp))

`submit_feedback` emails plain-text feedback about Penpot MCP to the team that runs your Penpot instance. The agent sends it only when you ask or approve, and the email includes your name and email address. It needs your MCP key: the remote setup already sends it, and in local MCP you send it in an `Authorization: Bearer YOUR_MCP_KEY` header.

Because **remote MCP** does not expose local file-system access:

* `import_image` from local paths is not available.
* `export_shape` is available, but limited compared to local mode (for example, no direct export to local file paths).

<div class="advice">

### Agents can edit designs

**Be mindful:** when MCP is connected, your AI client can run **write operations** that change the file in the selected session (create, rename, move, delete, restyle, etc.). To stay safe:

* Start with **read-only** actions (inspect, list, export) to verify your setup.
* Ask the agent to **describe the intended changes** before applying them.
* Prefer **small, reversible steps** over large “refactor everything” requests.
</div>

***

## Quick start

If you just want to try Penpot AI workflows quickly through the MCP, follow this path for the **hosted (remote) MCP server**.

### Remote MCP in 3 steps

Use this path if your MCP client can sign in to remote MCP servers (OAuth), for example Claude Code, Codex, or Claude.ai custom connectors. It works in the official SaaS and in self-hosted instances that [enable it](/technical-guide/configuration/#mcp-sign-in).

1. #### Add the server to your MCP client
   Use the server URL without a key:

   ```
   https://<your-penpot-domain>/mcp/stream
   ```

   In the official SaaS the domain is `design.penpot.app`. See [Connect your MCP client](#connect-your-mcp-client) for client-specific commands.

2. #### Sign in and allow access
   Your client opens Penpot in the browser. Sign in if needed, check the client name and your account, and choose **Allow access**. Penpot enables MCP and creates your MCP key if you do not have one yet. If you already have a key, Penpot keeps it. Your client stores the key; you never need to copy it.

3. #### Open a Penpot file and connect MCP
   In Penpot, open a design file and choose **MCP → Connect** in the toolbar. Allowing access does not connect a file automatically.

<a id="remote-mcp-in-5-steps"></a>
### Remote MCP with an MCP key

Use this path if your client cannot sign in to remote MCP servers, or if your Penpot instance does not offer sign-in.

1. #### Enable MCP in Penpot
   Go to **Your account → Integrations → MCP Server** and enable the feature.

   ![MCP Server in Penpot Integrations, enable](/img/mcp/mcp-enable.webp)

2. #### Generate your MCP key
   If you do not have one yet, create it. The key is shown only once—store it safely.

   ![MCP Server in Penpot Integrations, generate key](/img/mcp/mcp-generate-key.webp)

3. #### Copy the server URL and the authorization header
   In the same Integrations section, copy the **server URL** and the **Authorization header** that holds your MCP key (`Authorization: Bearer YOUR_MCP_KEY`). The key goes in the header, not in the URL, because URLs end up in logs and browser history.

   ![MCP Server in Penpot Integrations, copy server url](/img/mcp/mcp-server-url.webp)

4. #### Add the server to your MCP client
   We recommend using the [add-mcp](https://github.com/neon-solutions/add-mcp) project for connecting your MCP client to the Penpot MCP server.
   With `npx` available, call

   ```shell
   npx -y add-mcp -g -n penpot <URL>
   ```

   and follow the interactive setup, then add the authorization header to the entry it creates, as your client's
   configuration describes. Alternatively, follow your client's instructions for connecting
   to a remote MCP server with a header; for example, in Claude Code:

   ```shell
   claude mcp add --transport http penpot <URL> --header "Authorization: Bearer YOUR_MCP_KEY"
   ```

   If your client can only take a URL and cannot send a header, you can still add the key to the URL as
   `?userToken=YOUR_MCP_KEY`. This form is **deprecated**: URLs are recorded in logs and browser history,
   Penpot logs a warning each time it is used, and the administrator of your Penpot instance may turn it off
   in a future release. For Claude Desktop, we recommend adding the Penpot MCP Server as a
   custom [connector](http://claude.ai/customize/connectors).
   See the section **Connect your MCP client** for more details on how to connect.

5. #### Open a Penpot file and connect MCP
   In Penpot, open a design file and choose **MCP → Connect** in the toolbar. Enabling MCP does not connect a file automatically.

![Managing MCP Server from Penpot Integrations](/img/mcp/mcp-manage.webp)

Once all five steps are done, your AI client should list Penpot tools.

### Keep the Penpot tab active

The MCP plugin runs inside your Penpot browser tab. If the browser puts that tab to sleep, freezes it, or unloads it to save memory, the MCP server cannot run tasks in Penpot until the tab wakes up again.

When this happens, MCP fails fast instead of waiting for a long task timeout:

* In Chrome and Chromium-based browsers, the plugin can report when the tab is being frozen.
* In Firefox, Safari, and other browsers that do not expose the same freeze event, MCP uses plugin heartbeats. If the browser stops running the plugin JavaScript, the heartbeat becomes stale and the MCP server reports that the Penpot tab appears to be suspended.
* If the browser unloads the tab completely, its plugin disconnects and that session is no longer available. Other connected sessions remain available.

To recover:

* If the tab was only suspended, focus it, wait until MCP reconnects, and retry the prompt.
* If the tab was unloaded or reloaded, connect again from the dashboard or a file. Copy the new session ID if your agent was using the previous one.

To reduce the chances of the browser putting Penpot to sleep during long MCP sessions:

| Browser | Recommended setting |
| --- | --- |
| Chrome | Go to **Settings → Performance → Always keep these sites active** and add your Penpot site. Pinning the Penpot tab also helps prevent Chrome tab deactivation. |
| Edge | Go to **Settings → System and performance** and add your Penpot site to the list of sites that should never be put to sleep, if that option is available in your Edge version. |
| Firefox | Firefox does not provide the same per-site keep-awake control. If tab unloading is a problem, advanced users can disable tab unloading with `browser.tabs.unloadOnLowMemory=false` in `about:config`, but this can increase memory use. |
| Safari | Safari does not provide a comparable per-site keep-awake setting. Keep the Penpot tab open and active during long MCP sessions. |

### First prompts to try

After connecting, start with **read-only prompts** to confirm everything works and to understand what the agent can see:

* "List pages in this file."
* "Show all components on this page."
* "Analyze the structure of this design and summarize it."
* "List the color styles and explain how they are used."

When you are comfortable with the responses, you can move on to **light write operations**, for example:

* "Create a color token set for primary colors based on this page."
* "Rename layers on this page to follow a consistent naming scheme. Describe what you will change before applying it."


<div class="advice">

### Model quality advice

For best results, use a strong model and a high-quality inference setup. 

Using a vision-language model (VLM) is required to enable image understanding; most commercially provided LLMs are VLMs. 

In any case, we recommend always using **frontier models**. The more complex the task is, the more the model will highly influence the quality of the results.

</div>

### Remote vs local MCP

You can use Penpot MCP server in two main ways:

* **Remote MCP server**
  * Hosted for you (no need to run anything on your machine).
  * Best option for most users, simpler installation and fewer moving parts.
  * Does **not** have privileged access to your local file system, it can only work with what Penpot exposes (design files, libraries, tokens, etc.).
  * The **server URL** is `https://<your-penpot-domain>/mcp/stream`. Clients that sign in to Penpot use it as it is. Other clients use the same URL and send your key, shown in **Your account → Integrations → MCP Server**, in a header:
    * `Authorization: Bearer YOUR_MCP_KEY`
    * The domain depends on the Penpot installation. In the official SaaS it will be `design.penpot.app`.
* **Local MCP server**
  * Runs on your own machine.
  * Intended for advanced users who are comfortable using the terminal.
  * Can offer extra capabilities such as controlled access to the local file system (for example, reading or writing asset files), depending on configuration.
  * You can start it locally via an npm package without cloning the full Penpot repository.

***

## Connect your MCP client

* **Remote MCP, signing in to Penpot**
  * URL: `https://<your-penpot-domain>/mcp/stream`, with no key.
  * Add the server to your client, then start the sign-in. Penpot opens in the browser and asks you to allow access. For example:
    * Claude Code: run `claude mcp add --transport http penpot https://<your-penpot-domain>/mcp/stream`, then run `/mcp`, select `penpot` and choose **Authenticate**.
    * Codex: run `codex mcp add penpot --url https://<your-penpot-domain>/mcp/stream`, then `codex mcp login penpot`.
    * Claude.ai and Claude Desktop: add a custom [connector](http://claude.ai/customize/connectors) with the URL above and choose **Connect**.
    * Other clients: follow your client's instructions for remote MCP servers that use OAuth.
* **Remote MCP, with the MCP key in a header**
  * URL: `https://<your-penpot-domain>/mcp/stream`, and the header `Authorization: Bearer YOUR_MCP_KEY` (copy both from your Penpot account overview).
  * Configure your MCP client with `npx -y add-mcp -g -n penpot <URL>` and add the header to its entry, or follow your client's instructions for connecting to a remote MCP server with a header. In Claude Code: `claude mcp add --transport http penpot <URL> --header "Authorization: Bearer YOUR_MCP_KEY"`.
  * Use this option for clients that cannot sign in, or if your Penpot instance does not offer sign-in.
  * For a client that can only take a URL, add the key as `?userToken=YOUR_MCP_KEY`. This form is deprecated, it is recorded in logs and browser history, and the administrator of your Penpot instance may turn it off.
* **Local MCP**
  * Configure your MCP client with `npx -y add-mcp -g -n penpot http://localhost:4401/mcp` (adjust the port if you changed `PENPOT_MCP_SERVER_PORT`) or by following your client's instructions for connecting to an HTTP MCP server.

Note: For clients that do not support HTTP servers directly (like Claude Desktop), the local MCP server can be connected via [mcp-remote](https://github.com/geelen/mcp-remote) as follows:

```json
{
  "mcpServers": {
    "penpot": {
      "command": "npx",
      "args": ["-y", "mcp-remote", "<URL>", "--allow-http"]
    }
  }
}
```

### Final check

In Penpot, open a file and choose **MCP → Connect** in the toolbar, then run a read-only prompt first.


***

## Remote MCP server

Remote MCP is the easiest way to start using AI agents with Penpot. It's hosted for you, so you don't need to install or run anything on your machine.

<a id="install-and-activate-remote"></a>
### Install and activate

If your client signs in to Penpot, you can skip this section: allowing access from the client enables MCP and creates your key. See [Remote MCP in 3 steps](#remote-mcp-in-3-steps).

1. Open **Your account → Integrations**.
2. In the **MCP Server** section, read the short description to confirm that feature is available for your account.
3. Use the **Status** toggle to enable MCP Server. Penpot remembers this state per user across sessions. You still need to connect each tab explicitly.
4. If this is your first time, Penpot will ask you to **generate an MCP key**. The key is shown only once, store it safely.
   * Treat the MCP key like a password/token: do not share it in screenshots, logs, or code samples.
5. Once enabled, you will see:
   * The **server URL** (used later in your MCP client).
   * An action to **copy** the URL to the clipboard.
   * The **Authorization header** that holds your MCP key (used later in your MCP client), with its own **copy** action.
   * A link to **How to configure MCP clients** (this Help Center content).

<a id="connect-remote"></a>
### Connect

There are two ways to connect a client in remote mode:

* **Sign in to Penpot.** Add `https://<your-penpot-domain>/mcp/stream` to your client without a key. When the client starts the sign-in, Penpot opens in the browser. If you are not logged in, Penpot asks you to log in first. The approval page shows the client that is asking for access and the account you are signed in with. Choose **Allow access** to connect, or **Cancel** to stop without changing anything.
* **Use the MCP key.** Use the URL and the `Authorization: Bearer` header shown in **Your account → Integrations → MCP Server**. A key in the URL as `userToken` still works for now, but it is deprecated.

Allowing access enables MCP for your account and gives the client your MCP key. Penpot creates a key only if you do not have a valid one; an existing key stays the same, so clients that already use it keep working. The client receives the key directly from Penpot. It never appears in the browser address bar.

If the approval page says the request expired or was already used, start the connection again from your MCP client.

See the section [Connect your MCP client](#connect-your-mcp-client) for details on how to connect.

### Setup videos

<figure>
  <iframe
    width="672px"
    height="378px"
    src="https://www.youtube.com/embed/hBn1iutWSq4?rel=0"
    title="Penpot MCP Server: Remote Setup in 5 Min | OpenCode + OpenRouter"
    frameborder="0"
    loading="lazy"
    allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share"
    referrerpolicy="strict-origin-when-cross-origin"
    allowfullscreen>
  </iframe>
  <figcaption>Penpot MCP Server – Remote setup with OpenCode and OpenRouter</figcaption>
</figure>

<figure>
  <iframe
    width="672px"
    height="378px"
    src="https://www.youtube.com/embed/QeSFO0h7GGY?rel=0"
    title="Penpot MCP Server Remote Setup in 1 Minute | Cursor"
    frameborder="0"
    loading="lazy"
    allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share"
    referrerpolicy="strict-origin-when-cross-origin"
    allowfullscreen>
  </iframe>
  <figcaption>Penpot MCP Server – Remote setup with Cursor</figcaption>
</figure>

<a id="use-remote"></a>
### Use

Once everything is configured, day-to-day use of Penpot MCP follows a simple pattern.

#### Run

1. **Enable MCP**
   * Go to **Your account → Integrations → MCP Server** and set **Status** to **Enabled**.
2. **Connect plugin**:
   * Open a design file and choose **MCP → Connect** in the toolbar. Repeat in each tab you want the agent to access.
3. **Run prompts**:
   * Open your MCP client and start with read-only prompts first (`list`, `inspect`, `analyze`), then continue with write actions.

Requests target the selected MCP session. See [Working with multiple files](#working-with-multiple-files) to choose a session.

#### Manage

Most management happens in **Your account → Integrations → MCP Server**.

**Enable or disable MCP Server**

Use the **Status** toggle to enable or disable MCP Server. When disabling, Penpot shows a confirmation message (for example, `MCP server successfully disabled`).

**View and copy the server URL**

The information block explains what the URL is for and lets you **Copy link**. Copying the URL shows a confirmation toast (for example, `Link copied to clipboard`).

**Create MCP key**

If no key exists and you enable MCP, a modal guides you through creating one. The modal explains that the key is required for configuring clients and is shown only once. After creating the key, Penpot displays the MCP key itself (copy it safely, it won't be shown again), the expiration date for the key, and a ready-to-use configuration snippet in JSON format that you can copy directly into your MCP client configuration file. The configuration includes the server URL and your MCP key as an `Authorization: Bearer` header.

**Regenerate MCP key**

The **Regenerate MCP key** action immediately revokes the current key. A warning explains that any client using the old key will stop working until you update its configuration. This includes clients connected by signing in to Penpot: sign in again from those clients to give them the new key. After regenerating, Penpot shows the new key and an updated configuration snippet with the new key that you need to copy into your MCP client configuration.

**Expired key state**

If your key is expired, an error block explains that the connection cannot be established until you regenerate the key. Regenerating the key clears the error state. Signing in again from a client also replaces an expired key with a new one.

Security recommendations to highlight in the Help Center:

* Treat your MCP key like a password or access token, do not share it in screenshots or code samples.
* Regenerate the key if you suspect it may have leaked. Clients connected by signing in to Penpot hold the same key, so regenerating it disconnects them too.
* Disabling MCP Server disconnects your integrated sessions. Disconnecting one tab stops access through that connection; other connected sessions remain available.

***

## Local MCP server

Local MCP is for users who want more control or need access to local resources. It runs on your own machine and requires some technical setup.



<a id="install-and-activate-local"></a>
### Install and activate

Use npm as the recommended setup path.

At a high level:

1. Make sure you have Node.js installed (tested with `v22`; `v20` should also work).
2. Start the MCP server and plugin server from your terminal:

```json
npx @penpot/mcp@stable
```

Leave this terminal running while you use MCP.

3. Open `https://design.penpot.app` and any design file.

4. Go to **Plugins → Load from URL** and use: `http://localhost:4400/manifest.json`.

5. Run the plugin and click **Connect to MCP server**.

6. Make sure the plugin shows **Connected** and keep the plugin window open while working with AI agents. The plugin displays the session ID and a **Copy** button.

> Some Chromium-based browsers may block the connection from `https://design.penpot.app` to `http://localhost`. If that happens, explicitly allow local network access or use a browser like Firefox.

For advanced or repository-based workflows, see the [MCP README](https://github.com/penpot/penpot/blob/main/mcp/README.md) in the Penpot repository.

### Setup video

<figure>
  <iframe
    width="672px"
    height="378px"
    src="https://www.youtube.com/embed/xfgf0kKGOoc?rel=0"
    title="Penpot MCP Server Local Setup"
    frameborder="0"
    loading="lazy"
    allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share"
    referrerpolicy="strict-origin-when-cross-origin"
    allowfullscreen>
  </iframe>
  <figcaption>Penpot MCP Server – Local setup</figcaption>
</figure>

<a id="connect-local"></a>
### Connect

See the section **Connect your MCP client** for details on how to connect.

<a id="use-local"></a>
### Use

Once everything is configured, day-to-day use of Penpot MCP follows a simple pattern.

#### Run

1. **Start MCP**

   Run `npx -y @penpot/mcp@stable` (production), and keep that terminal running.
2. **Connect plugin**

   In Penpot, load `http://localhost:4400/manifest.json`, run the plugin, and click **Connect to MCP server**.
3. **Run prompts**

   Open your MCP client and start with read-only prompts first (`list`, `inspect`, `analyze`), then continue with write actions.

Requests target the selected MCP session. See [Working with multiple files](#working-with-multiple-files) to choose a session.

#### Manage

For local MCP setups, management is simpler.

**Start or stop the MCP server**

Use the start command from the **Run** section above. To stop the server, press `Ctrl+C` in the terminal where it is running. If the process does not stop cleanly, close the remaining Node.js process from your system process manager (or terminate it by killing the processes in the terminal).

**Restart the plugin connection**

If the plugin disconnects, reload it from `http://localhost:4400/manifest.json` in Penpot and click **Connect to MCP server** again.

***

## Help & Guides

These resources complement the MCP server documentation:

* <a href="/mcp/good-prompting-practices-design/" target="_blank" rel="noopener">Good prompting practices (design)</a>
* <a href="/mcp/prompting-token-aware/" target="_blank" rel="noopener">Prompting in a token-aware way</a>
* <a href="/mcp/design-file-structure-best-practices/" target="_blank" rel="noopener">Design file structure and best practices</a>
* <a href="https://www.youtube.com/watch?v=CfvcgMQEmLk&list=PLgcCPfOv5v57SKMuw1NmS0-lkAXevpn10" target="_blank" rel="noopener">Penpot MCP video playlist</a>

***

## Troubleshooting

**If connections fail**, try this checklist:

* Restart the MCP server process.
* Restart the plugin connection in Penpot.
* Restart your MCP client (Cursor, Claude Code, etc.), or trigger an MCP server reconnection from the client if available.
* Keep the plugin window open in Penpot while using MCP.

**Found an issue** or something you think could be improved? You have several options:

* Open an issue [on GitHub](https://github.com/penpot/penpot/issues/new/choose)
* Open a thread at [the Penpot Community](https://community.penpot.app/)
* Write us at [support@penpot.app](mailto:support@penpot.app)
