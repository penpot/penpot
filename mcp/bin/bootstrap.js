#!/usr/bin/env node

// Shared source/package bootstrap. Keep the existing install -> build -> start
// workflow, with desktop preparation selected by an option rather than another command.
const childProcess = require("node:child_process");
const path = require("node:path");

/** Validates options before installing or building anything. */
function parseOptions(args, env = process.env) {
  let desktop = env.PENPOT_MCP_DESKTOP === "true";
  let help = false;
  for (const arg of args) {
    if (arg === "--desktop") {
      desktop = true;
    } else if (arg === "--help" || arg === "-h") {
      help = true;
    } else if (arg !== "--") {
      throw new Error(`Unknown bootstrap option: ${arg}`);
    }
  }
  return { desktop, help };
}

/**
 * Installs, builds and starts the selected local mode.
 * npm_execpath may be a JS entry point or a native pnpm executable. Invoking it
 * directly also supports Windows paths containing spaces without shell quoting.
 */
function runBootstrap(args, env = process.env) {
  const options = parseOptions(args, env);
  if (options.help) {
    console.log("Usage: pnpm run bootstrap [--desktop]");
    console.log("Install dependencies, build and start the local MCP server.");
    console.log("  --desktop  Prepare the desktop runtime and enable desktop tools.");
    return 0;
  }
  const pnpm = env.npm_execpath || "pnpm";
  const javascript = /\.[cm]?js$/i.test(pnpm);
  const executable = javascript ? process.execPath : pnpm;
  const prefix = javascript ? [pnpm] : [];
  const steps = [["-r", "install"], ["run", "build"]];
  if (options.desktop) {
    steps.push(["run", "build:desktop"], ["--filter", "mcp-server", "run", "start", "--desktop"]);
  } else {
    steps.push(["run", "start"]);
  }
  for (const step of steps) {
    const result = childProcess.spawnSync(executable, [...prefix, ...step], {
      cwd: path.resolve(__dirname, ".."),
      env,
      stdio: "inherit",
      // Fallback shims need cmd.exe; known pnpm JS/native paths do not.
      shell: process.platform === "win32" && (pnpm === "pnpm" || /\.cmd$/i.test(pnpm)),
    });
    if (result.error) {
      throw result.error;
    }
    if (result.status !== 0) {
      return result.status ?? 1;
    }
  }
  return 0;
}

module.exports = { parseOptions, runBootstrap };

if (require.main === module) {
  try {
    process.exitCode = runBootstrap(process.argv.slice(2));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
