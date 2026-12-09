#!/usr/bin/env node
"use strict";

const http = require("node:http");
const fs = require("node:fs");
const path = require("node:path");
const os = require("node:os");
const { spawn } = require("node:child_process");
const { createRequire } = require("node:module");
const { pathToFileURL } = require("node:url");

/**
 * Error thrown for runner-level failures (missing build, browser launch error,
 * page load timeout, invalid CLI arguments), as opposed to failing tests.
 */
class RunnerError extends Error {
  constructor(message) {
    super(message);
    this.name = "RunnerError";
  }
}

const MIME_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".mjs": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json",
  ".map": "application/json",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg",
  ".gif": "image/gif",
  ".webp": "image/webp",
  ".ico": "image/x-icon",
  ".wasm": "application/wasm",
  ".woff": "font/woff",
  ".woff2": "font/woff2",
  ".ttf": "font/ttf",
  ".txt": "text/plain; charset=utf-8",
  ".xml": "application/xml; charset=utf-8",
};

const USAGE = [
  "Usage: shadow-cljs-browser-test <test-dir-or-url> [options]",
  "",
  "Options:",
  "  --test=<ns-or-id>          Only run these namespaces or test IDs (comma-separated)",
  "  --filter=<text>            Substring filter for tests (comma-separated)",
  "  --json                     Print JSON report instead of plain text",
  "  --console                  Echo page console output and uncaught errors to stderr",
  "  --driver=auto|playwright|cdp",
  "                             Browser automation driver (default: auto)",
  "  --browser=chromium|firefox|webkit",
  "                             Playwright browser to use (default: chromium)",
  "  --chrome=<path>            Path to Chromium/Chrome executable",
  "  --executable-path=<path>   Alias for --chrome",
  "  --headed                   Run browser with visible UI instead of headless",
  "  --timeout=<ms>             Timeout in ms (default: 120000)",
  "  -h, --help                 Show this help message",
].join("\n");

const VALID_DRIVERS = new Set(["auto", "playwright", "cdp"]);
const VALID_BROWSERS = new Set(["chromium", "firefox", "webkit"]);

function appendCommaValue(existing, addition) {
  if (!addition) return existing;
  return existing ? `${existing},${addition}` : addition;
}

/**
 * Parse CLI arguments into an options object for `run()`.
 */
function parseArgs(argv, defaults = {}) {
  const opts = {
    target: null,
    test: null,
    filter: null,
    json: false,
    console: false,
    driver: "auto",
    browser: "chromium",
    executablePath: null,
    headless: true,
    timeout: 120000,
    help: false,
    ...defaults,
  };

  const args = Array.isArray(argv) ? argv : [];
  for (let i = 0; i < args.length; i++) {
    const arg = args[i];

    const takeValue = (flag) => {
      const eq = arg.indexOf("=");
      if (eq !== -1) return arg.slice(eq + 1);
      if (i + 1 >= args.length) {
        throw new RunnerError(`Missing value for ${flag}\n\n${USAGE}`);
      }
      i += 1;
      return args[i];
    };

    if (arg === "-h" || arg === "--help") {
      opts.help = true;
    } else if (arg === "--json") {
      opts.json = true;
    } else if (arg === "--console") {
      opts.console = true;
    } else if (arg === "--headed") {
      opts.headless = false;
    } else if (arg === "--test" || arg.startsWith("--test=")) {
      opts.test = appendCommaValue(opts.test, takeValue("--test"));
    } else if (arg === "--filter" || arg.startsWith("--filter=")) {
      opts.filter = appendCommaValue(opts.filter, takeValue("--filter"));
    } else if (arg === "--driver" || arg.startsWith("--driver=")) {
      opts.driver = takeValue("--driver");
    } else if (arg === "--browser" || arg.startsWith("--browser=")) {
      opts.browser = takeValue("--browser");
    } else if (arg === "--chrome" || arg.startsWith("--chrome=")) {
      opts.executablePath = takeValue("--chrome");
    } else if (arg === "--executable-path" || arg.startsWith("--executable-path=")) {
      opts.executablePath = takeValue("--executable-path");
    } else if (arg === "--timeout" || arg.startsWith("--timeout=")) {
      const raw = takeValue("--timeout");
      if (!/^\d+$/.test(raw)) {
        throw new RunnerError(`Invalid --timeout value: ${raw}`);
      }
      const n = Number.parseInt(raw, 10);
      if (!Number.isFinite(n) || n <= 0) {
        throw new RunnerError(`Invalid --timeout value: ${raw}`);
      }
      opts.timeout = n;
    } else if (arg.startsWith("-")) {
      throw new RunnerError(`Unknown option: ${arg}\n\n${USAGE}`);
    } else {
      opts.target = arg;
    }
  }

  if (!VALID_DRIVERS.has(opts.driver)) {
    throw new RunnerError(`Invalid --driver "${opts.driver}". Expected one of: auto, playwright, cdp.`);
  }
  if (!VALID_BROWSERS.has(opts.browser)) {
    throw new RunnerError(`Invalid --browser "${opts.browser}". Expected one of: chromium, firefox, webkit.`);
  }
  if (!opts.help && !opts.target) {
    throw new RunnerError(USAGE);
  }

  return opts;
}

function normalizeCommaParam(value) {
  if (Array.isArray(value)) {
    return value.map((v) => String(v).trim()).filter(Boolean).join(",");
  }
  if (typeof value === "string") {
    return value.trim();
  }
  return "";
}

/**
 * Append `test` and `filter` query parameters to a runner URL.
 */
function buildTestUrl(baseUrl, { test, filter } = {}) {
  const url = new URL(baseUrl);
  const testParam = normalizeCommaParam(test);
  const filterParam = normalizeCommaParam(filter);
  if (testParam) url.searchParams.set("test", testParam);
  if (filterParam) url.searchParams.set("filter", filterParam);
  return url.toString();
}

/**
 * Start a minimal static HTTP server for a compiled `:browser-test` directory.
 */
function serveDir(dir, { host = "127.0.0.1", port = 0 } = {}) {
  const root = path.resolve(dir);
  if (!fs.existsSync(path.join(root, "index.html"))) {
    throw new RunnerError(
      `${root}/index.html not found. Compile the :browser-test build first, eg. npx shadow-cljs compile test`
    );
  }

  const server = http.createServer((req, res) => {
    let urlPath;
    try {
      urlPath = decodeURIComponent(new URL(req.url, "http://localhost").pathname);
    } catch {
      res.writeHead(400).end();
      return;
    }

    const relReq = urlPath.replace(/^\/+/, "");
    const targetRel = !relReq || urlPath.endsWith("/") ? path.join(relReq, "index.html") : relReq;
    const file = path.resolve(root, targetRel);
    const rel = path.relative(root, file);
    if (rel.startsWith("..") || path.isAbsolute(rel)) {
      res.writeHead(403).end();
      return;
    }

    fs.readFile(file, (err, data) => {
      if (err) {
        res.writeHead(404).end();
        return;
      }
      res.writeHead(200, {
        "content-type": MIME_TYPES[path.extname(file)] || "application/octet-stream",
        "cache-control": "no-store",
      });
      res.end(data);
    });
  });

  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(port, host, () => {
      server.removeListener("error", reject);
      const addr = server.address();
      const actualPort = typeof addr === "object" && addr ? addr.port : port;
      const formatHost = host.includes(":") ? `[${host}]` : host;
      let closed = false;
      resolve({
        server,
        port: actualPort,
        url: `http://${formatHost}:${actualPort}/`,
        close() {
          if (closed || !server.listening) return Promise.resolve();
          closed = true;
          return new Promise((res) => {
            server.close(() => res());
            if (typeof server.closeAllConnections === "function") {
              server.closeAllConnections();
            }
          });
        },
      });
    });
  });
}

function isExecutableFile(filePath) {
  try {
    if (!fs.statSync(filePath).isFile()) return false;
    if (process.platform !== "win32") {
      fs.accessSync(filePath, fs.constants.X_OK);
    }
    return true;
  } catch {
    return false;
  }
}

function findInPath(names) {
  const pathEnv = process.env.PATH || "";
  const dirs = pathEnv.split(path.delimiter).filter(Boolean);
  for (const name of names) {
    for (const dir of dirs) {
      const candidate = path.join(dir, name);
      if (isExecutableFile(candidate)) return candidate;
    }
  }
  return null;
}

/**
 * Locate a local Chromium/Chrome executable, or return null if none is found.
 * Throws RunnerError if an explicit path or CHROME_BIN is set but missing.
 */
function findChrome(explicitPath) {
  if (explicitPath) {
    if (!isExecutableFile(explicitPath)) {
      throw new RunnerError(`Chromium/Chrome binary not found or not executable: ${explicitPath}`);
    }
    return explicitPath;
  }

  if (process.env.CHROME_BIN) {
    if (!isExecutableFile(process.env.CHROME_BIN)) {
      throw new RunnerError(`CHROME_BIN binary not found or not executable: ${process.env.CHROME_BIN}`);
    }
    return process.env.CHROME_BIN;
  }

  if (process.platform === "darwin") {
    const macCandidates = [
      "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
      "/Applications/Chromium.app/Contents/MacOS/Chromium",
      "/Applications/Google Chrome Canary.app/Contents/MacOS/Google Chrome Canary",
      "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser",
      "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
    ];
    for (const candidate of macCandidates) {
      if (isExecutableFile(candidate)) return candidate;
    }
    return findInPath(["google-chrome", "chromium", "chromium-browser"]);
  }

  if (process.platform === "win32") {
    const winRoots = [
      process.env.PROGRAMFILES,
      process.env["PROGRAMFILES(X86)"],
      process.env.LOCALAPPDATA,
    ].filter(Boolean);
    const suffixes = [
      path.join("Google", "Chrome", "Application", "chrome.exe"),
      path.join("Chromium", "Application", "chrome.exe"),
      path.join("Microsoft", "Edge", "Application", "msedge.exe"),
    ];
    for (const root of winRoots) {
      for (const suffix of suffixes) {
        const candidate = path.join(root, suffix);
        if (isExecutableFile(candidate)) return candidate;
      }
    }
    return findInPath(["chrome.exe", "msedge.exe", "chromium.exe"]);
  }

  const fromPath = findInPath([
    "chromium",
    "chromium-browser",
    "google-chrome",
    "google-chrome-stable",
    "microsoft-edge",
  ]);
  if (fromPath) return fromPath;

  const linuxFallbacks = [
    "/usr/bin/chromium",
    "/usr/bin/chromium-browser",
    "/usr/bin/google-chrome",
    "/usr/bin/google-chrome-stable",
    "/snap/bin/chromium",
  ];
  for (const candidate of linuxFallbacks) {
    if (isExecutableFile(candidate)) return candidate;
  }

  return null;
}

async function tryLoadModule(req, name) {
  let resolved;
  try {
    resolved = req.resolve(name);
  } catch (err) {
    if (err && err.code === "MODULE_NOT_FOUND") return null;
    throw err;
  }

  try {
    return req(resolved);
  } catch (err) {
    if (err && err.code === "ERR_REQUIRE_ESM") {
      return await import(pathToFileURL(resolved).href);
    }
    throw err;
  }
}

/**
 * Attempt to load `playwright` or `playwright-core` from the user's working
 * directory first, then fall back to normal module resolution.
 */
async function loadPlaywright() {
  const cwdRequire = createRequire(path.resolve(process.cwd(), "package.json"));
  const resolvers = [cwdRequire, require];

  for (const name of ["playwright", "playwright-core"]) {
    for (const req of resolvers) {
      const mod = await tryLoadModule(req, name);
      if (mod) return { playwright: mod, name };
    }
  }
  return null;
}

function exitCodeForStatus(status) {
  if (status === "passed") return 0;
  if (status === "failed") return 1;
  return 2;
}

function createDeadline(timeout) {
  const deadline = Date.now() + timeout;
  return () => Math.max(1, deadline - Date.now());
}

function formatError(err) {
  return err && (err.stack || err.message) ? (err.stack || err.message) : String(err);
}

/**
 * Run `:browser-test` on an existing Playwright `page` without closing it.
 */
async function runOnPlaywrightPage(page, url, opts = {}) {
  const timeout = opts.timeout ?? 120000;
  const readyTimeout = opts.readyTimeout ?? 30000;
  const logConsole = Boolean(opts.console);
  const onConsole = typeof opts.onConsole === "function" ? opts.onConsole : null;
  const onPageError = typeof opts.onPageError === "function" ? opts.onPageError : null;

  const remaining = createDeadline(timeout);
  const pageErrors = [];

  const handlePageError = (err) => {
    const desc = formatError(err);
    pageErrors.push(desc);
    if (onPageError) onPageError(err);
    if (logConsole) console.error(`[pageerror] ${desc}`);
  };

  const handleConsole = (msg) => {
    const type = msg.type();
    const text = msg.text();
    if (onConsole) onConsole({ type, text });
    if (logConsole) console.error(`[console.${type}] ${text}`);
  };

  page.on("pageerror", handlePageError);
  const attachConsole = logConsole || Boolean(onConsole);
  if (attachConsole) {
    page.on("console", handleConsole);
  }

  try {
    await page.goto(url, { timeout: remaining() });

    try {
      await page.waitForFunction(
        () => Boolean(window.shadowTest && typeof window.shadowTest.done === "function"),
        null,
        { timeout: Math.min(remaining(), readyTimeout) }
      );
    } catch {
      const errors = pageErrors.length ? `\nPage errors:\n  ${pageErrors.join("\n  ")}` : "";
      throw new RunnerError(
        `The page at ${url} did not load the shadow-cljs test runner (window.shadowTest).${errors}`
      );
    }

    const done = page.evaluate(() => window.shadowTest.done());
    done.catch(() => {});

    let timer = null;
    let report;
    try {
      report = await Promise.race([
        done,
        new Promise((resolve) => {
          timer = setTimeout(() => resolve(null), remaining());
        }),
      ]);
    } finally {
      if (timer) clearTimeout(timer);
    }

    if (!report) {
      throw new RunnerError(`Tests did not complete within ${timeout}ms.`);
    }

    const text = await page.evaluate(() => window.shadowTest.text());
    const status = report.status;
    return {
      status,
      exitCode: exitCodeForStatus(status),
      report,
      text,
      pageErrors,
    };
  } finally {
    page.off("pageerror", handlePageError);
    if (attachConsole) {
      page.off("console", handleConsole);
    }
  }
}

function httpGetJson(url) {
  return new Promise((resolve, reject) => {
    const req = http.get(url, (res) => {
      let body = "";
      res.setEncoding("utf8");
      res.on("data", (chunk) => {
        body += chunk;
      });
      res.on("end", () => {
        if (res.statusCode && res.statusCode >= 400) {
          reject(new RunnerError(`HTTP ${res.statusCode} from ${url}`));
          return;
        }
        try {
          resolve(JSON.parse(body));
        } catch (err) {
          reject(new RunnerError(`Invalid JSON from ${url}: ${err.message}`));
        }
      });
    });
    req.on("error", reject);
  });
}

async function waitForPageTarget(port, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  let lastErr = null;
  while (Date.now() < deadline) {
    try {
      const targets = await httpGetJson(`http://127.0.0.1:${port}/json/list`);
      const pageTarget = targets.find((t) => t.type === "page") || targets[0];
      if (pageTarget && pageTarget.webSocketDebuggerUrl) {
        return pageTarget;
      }
    } catch (err) {
      lastErr = err;
    }
    await new Promise((r) => setTimeout(r, 50));
  }
  throw new RunnerError(
    `No debuggable Chromium page target found.${lastErr ? ` (${lastErr.message})` : ""}`
  );
}

function launchChromium(chromeBin, userDataDir, opts = {}) {
  return new Promise((resolve, reject) => {
    const headless = opts.headless !== false;
    const extraArgs = (opts.launchOptions && Array.isArray(opts.launchOptions.args))
      ? opts.launchOptions.args
      : [];

    const args = [
      ...(headless ? ["--headless=new", "--disable-gpu"] : []),
      "--no-sandbox",
      "--disable-dev-shm-usage",
      "--remote-debugging-port=0",
      "--no-first-run",
      "--no-default-browser-check",
      `--user-data-dir=${userDataDir}`,
      ...extraArgs,
      "about:blank",
    ];

    const proc = spawn(chromeBin, args, { stdio: ["ignore", "pipe", "pipe"] });

    let settled = false;
    let stderr = "";
    const timer = setTimeout(() => {
      if (settled) return;
      settled = true;
      proc.kill("SIGKILL");
      reject(new RunnerError(`Timed out launching Chromium.\n${stderr}`));
    }, 15000);

    const finishError = (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      reject(err);
    };

    proc.on("error", (err) => {
      finishError(new RunnerError(`Failed to launch Chromium: ${err.message}`));
    });

    proc.stderr.on("data", (chunk) => {
      if (settled) return;
      stderr += chunk.toString();
      const match = stderr.match(/DevTools listening on (ws:\/\/[^\s]+)/);
      if (match) {
        settled = true;
        clearTimeout(timer);
        const port = new URL(match[1]).port;
        resolve({ proc, port });
      }
    });

    proc.on("exit", (code) => {
      finishError(new RunnerError(`Chromium exited prematurely with code ${code}.\n${stderr}`));
    });
  });
}

function getWebSocketCtor() {
  if (typeof globalThis.WebSocket === "function") return globalThis.WebSocket;
  return require("ws");
}

function connectCDP(wsUrl) {
  const WS = getWebSocketCtor();
  return new Promise((resolve, reject) => {
    const ws = new WS(wsUrl);
    let nextId = 1;
    let opened = false;
    const pending = new Map();
    const listeners = new Map();

    const rejectAllPending = (err) => {
      for (const { rej } of pending.values()) {
        rej(err);
      }
      pending.clear();
    };

    const onOpen = () => {
      opened = true;
      resolve({
        send(method, params = {}) {
          const id = nextId++;
          return new Promise((res, rej) => {
            pending.set(id, { res, rej });
            try {
              ws.send(JSON.stringify({ id, method, params }));
            } catch (err) {
              pending.delete(id);
              rej(err);
            }
          });
        },
        on(method, fn) {
          if (!listeners.has(method)) listeners.set(method, []);
          listeners.get(method).push(fn);
        },
        close() {
          try {
            ws.close();
          } catch {}
        },
      });
    };

    const onError = (err) => {
      const msg = (err && err.message) || "connection failed";
      const runnerErr = new RunnerError(`CDP WebSocket error: ${msg}`);
      if (!opened) reject(runnerErr);
      else rejectAllPending(runnerErr);
    };

    const onClose = () => {
      const runnerErr = new RunnerError("CDP WebSocket closed unexpectedly.");
      if (!opened) reject(runnerErr);
      else rejectAllPending(runnerErr);
    };

    const onMessage = (rawData) => {
      const text = typeof rawData === "string"
        ? rawData
        : Buffer.isBuffer(rawData)
          ? rawData.toString("utf8")
          : String(rawData);
      const msg = JSON.parse(text);
      if (msg.id && pending.has(msg.id)) {
        const { res, rej } = pending.get(msg.id);
        pending.delete(msg.id);
        if (msg.error) rej(new RunnerError(`CDP error: ${msg.error.message}`));
        else res(msg.result);
      } else if (msg.method && listeners.has(msg.method)) {
        for (const fn of listeners.get(msg.method)) fn(msg.params);
      }
    };

    if (typeof ws.addEventListener === "function") {
      ws.addEventListener("open", onOpen);
      ws.addEventListener("error", onError);
      ws.addEventListener("close", onClose);
      ws.addEventListener("message", (ev) => onMessage(ev.data));
    } else {
      ws.on("open", onOpen);
      ws.on("error", onError);
      ws.on("close", onClose);
      ws.on("message", onMessage);
    }
  });
}

async function evalCDP(cdp, expression, awaitPromise = false) {
  const res = await cdp.send("Runtime.evaluate", {
    expression,
    returnByValue: true,
    awaitPromise,
  });
  if (res.exceptionDetails) {
    const txt = (res.exceptionDetails.exception && res.exceptionDetails.exception.description)
      || res.exceptionDetails.text;
    throw new RunnerError(`Page JS error: ${txt}`);
  }
  return res.result ? res.result.value : undefined;
}

function formatRemoteArg(arg) {
  if (!arg) return "";
  if (Object.prototype.hasOwnProperty.call(arg, "value")) return String(arg.value);
  if (arg.unserializableValue !== undefined) return String(arg.unserializableValue);
  if (arg.description !== undefined) return String(arg.description);
  return arg.type || "";
}

async function stopProcess(proc) {
  if (!proc || proc.exitCode !== null || proc.signalCode !== null) return;
  await new Promise((resolve) => {
    let done = false;
    const finish = () => {
      if (done) return;
      done = true;
      clearTimeout(killTimer);
      resolve();
    };
    proc.once("exit", finish);
    try {
      proc.kill("SIGTERM");
    } catch {
      finish();
      return;
    }
    const killTimer = setTimeout(() => {
      try {
        proc.kill("SIGKILL");
      } catch {}
      finish();
    }, 2000);
    if (typeof killTimer.unref === "function") killTimer.unref();
  });
}

async function runWithCDP(url, chromeBin, opts = {}) {
  const timeout = opts.timeout ?? 120000;
  const readyTimeout = opts.readyTimeout ?? 30000;
  const logConsole = Boolean(opts.console);
  const onConsole = typeof opts.onConsole === "function" ? opts.onConsole : null;
  const onPageError = typeof opts.onPageError === "function" ? opts.onPageError : null;

  const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), "shadow-cljs-browser-test-"));
  let proc = null;
  let cdp = null;

  try {
    const launched = await launchChromium(chromeBin, userDataDir, opts);
    proc = launched.proc;

    const pageTarget = await waitForPageTarget(launched.port, 3000);
    cdp = await connectCDP(pageTarget.webSocketDebuggerUrl);
    await cdp.send("Page.enable");
    await cdp.send("Runtime.enable");

    const pageErrors = [];
    cdp.on("Runtime.exceptionThrown", (params) => {
      const details = params && params.exceptionDetails;
      const desc = (details && details.exception && details.exception.description)
        || (details && details.text)
        || "unknown error";
      pageErrors.push(desc);
      if (onPageError) onPageError(new Error(desc));
      if (logConsole) console.error(`[pageerror] ${desc}`);
    });

    if (logConsole || onConsole) {
      cdp.on("Runtime.consoleAPICalled", (params) => {
        const type = params.type || "log";
        const text = (params.args || []).map(formatRemoteArg).join(" ");
        if (onConsole) onConsole({ type, text });
        if (logConsole) console.error(`[console.${type}] ${text}`);
      });
    }

    const remaining = createDeadline(timeout);
    await cdp.send("Page.navigate", { url });

    const readyDeadline = Math.min(Date.now() + remaining(), Date.now() + readyTimeout);
    let ready = false;
    while (Date.now() < readyDeadline) {
      try {
        ready = Boolean(
          await evalCDP(cdp, "Boolean(window.shadowTest && typeof window.shadowTest.done === 'function')")
        );
        if (ready) break;
      } catch {
        // Ignore transient execution context resets during page navigation.
      }
      await new Promise((r) => setTimeout(r, 100));
    }

    if (!ready) {
      const errs = pageErrors.length ? `\nPage errors:\n  ${pageErrors.join("\n  ")}` : "";
      throw new RunnerError(
        `The page at ${url} did not load the shadow-cljs test runner (window.shadowTest).${errs}`
      );
    }

    const done = evalCDP(cdp, "window.shadowTest.done()", true);
    done.catch(() => {});

    let timer = null;
    let report;
    try {
      report = await Promise.race([
        done,
        new Promise((resolve) => {
          timer = setTimeout(() => resolve(null), remaining());
        }),
      ]);
    } finally {
      if (timer) clearTimeout(timer);
    }

    if (!report) {
      throw new RunnerError(`Tests did not complete within ${timeout}ms.`);
    }

    const text = await evalCDP(cdp, "window.shadowTest.text()");
    const status = report.status;
    return {
      status,
      exitCode: exitCodeForStatus(status),
      report,
      text,
      pageErrors,
    };
  } finally {
    if (cdp) {
      try {
        cdp.close();
      } catch {}
    }
    await stopProcess(proc);
    try {
      fs.rmSync(userDataDir, { recursive: true, force: true });
    } catch {}
  }
}

async function runWithPlaywrightBrowser(pw, browserName, url, opts) {
  const browserType = pw[browserName];
  if (!browserType) {
    throw new RunnerError(`Unknown Playwright browser: ${browserName}`);
  }

  const launchOpts = {
    headless: opts.headless !== false,
    ...(opts.executablePath ? { executablePath: opts.executablePath } : {}),
    ...(opts.launchOptions || {}),
  };

  const browser = await browserType.launch(launchOpts);
  try {
    const page = await browser.newPage();
    if (typeof opts.setupPage === "function") {
      await opts.setupPage(page);
    }
    return await runOnPlaywrightPage(page, url, opts);
  } finally {
    await browser.close();
  }
}

/**
 * Run a `:browser-test` build headlessly and return `{ status, exitCode, report, text, pageErrors }`.
 */
async function run(opts) {
  if (!opts || !opts.target) {
    throw new RunnerError("Missing required option: target");
  }

  let served = null;
  let baseUrl = opts.target;
  if (!/^https?:\/\//i.test(baseUrl)) {
    served = await serveDir(baseUrl);
    baseUrl = served.url;
  }

  try {
    const pageUrl = buildTestUrl(baseUrl, { test: opts.test, filter: opts.filter });

    if (opts.page) {
      if (typeof opts.setupPage === "function") {
        await opts.setupPage(opts.page);
      }
      return await runOnPlaywrightPage(opts.page, pageUrl, opts);
    }

    const driver = opts.driver || "auto";
    const browserName = opts.browser || "chromium";

    if (!VALID_DRIVERS.has(driver)) {
      throw new RunnerError(`Invalid driver "${driver}". Expected one of: auto, playwright, cdp.`);
    }
    if (!VALID_BROWSERS.has(browserName)) {
      throw new RunnerError(`Invalid browser "${browserName}". Expected one of: chromium, firefox, webkit.`);
    }

    if (driver === "cdp") {
      if (browserName !== "chromium") {
        throw new RunnerError(`CDP driver only supports chromium (got "${browserName}").`);
      }
      const chromeBin = findChrome(opts.executablePath);
      if (!chromeBin) {
        throw new RunnerError(
          "No Chromium/Chrome binary found. Install Chromium/Chrome, pass --chrome=<path>, or set CHROME_BIN."
        );
      }
      return await runWithCDP(pageUrl, chromeBin, opts);
    }

    if (driver === "playwright") {
      const loaded = await loadPlaywright();
      if (!loaded) {
        throw new RunnerError(
          "Playwright not found. Install it via: npm install --save-dev playwright && npx playwright install chromium"
        );
      }
      const pwOpts = { ...opts };
      if (
        loaded.name === "playwright-core" &&
        browserName === "chromium" &&
        !pwOpts.executablePath &&
        !(pwOpts.launchOptions && pwOpts.launchOptions.executablePath)
      ) {
        const chromeBin = findChrome();
        if (chromeBin) pwOpts.executablePath = chromeBin;
      }
      return await runWithPlaywrightBrowser(loaded.playwright, browserName, pageUrl, pwOpts);
    }

    // auto driver
    if (browserName !== "chromium") {
      const loaded = await loadPlaywright();
      if (!loaded) {
        throw new RunnerError(
          `Playwright is required for browser "${browserName}". Install it via: npm install --save-dev playwright && npx playwright install ${browserName}`
        );
      }
      return await runWithPlaywrightBrowser(loaded.playwright, browserName, pageUrl, opts);
    }

    if (opts.executablePath || process.env.CHROME_BIN) {
      const chromeBin = findChrome(opts.executablePath);
      return await runWithCDP(pageUrl, chromeBin, opts);
    }

    const loaded = await loadPlaywright();
    if (loaded) {
      const pwOpts = { ...opts };
      if (
        loaded.name === "playwright-core" &&
        !(pwOpts.launchOptions && pwOpts.launchOptions.executablePath)
      ) {
        const chromeBin = findChrome();
        if (chromeBin) pwOpts.executablePath = chromeBin;
      }
      return await runWithPlaywrightBrowser(loaded.playwright, "chromium", pageUrl, pwOpts);
    }

    const chromeBin = findChrome();
    if (chromeBin) {
      return await runWithCDP(pageUrl, chromeBin, opts);
    }

    throw new RunnerError(
      "No browser driver available. Either install Chromium/Chrome (or set CHROME_BIN), or install Playwright: npm install --save-dev playwright && npx playwright install chromium"
    );
  } finally {
    if (served) {
      await served.close();
    }
  }
}

/**
 * CLI entry point. Parses arguments, runs tests, prints report, and returns the exit code (0, 1, or 2).
 */
async function runCli(argv = process.argv.slice(2), defaults = {}) {
  try {
    const opts = parseArgs(argv, defaults);
    if (opts.help) {
      console.log(USAGE);
      return 0;
    }

    const result = await run(opts);
    if (opts.json) {
      console.log(JSON.stringify(result.report, null, 2));
    } else {
      console.log(result.text);
      if (result.status === "idle") {
        console.error("No tests ran.");
      }
    }

    return result.exitCode;
  } catch (err) {
    console.error(err instanceof RunnerError ? err.message : formatError(err));
    return 2;
  }
}

module.exports = {
  RunnerError,
  MIME_TYPES,
  USAGE,
  parseArgs,
  buildTestUrl,
  serveDir,
  findChrome,
  loadPlaywright,
  runOnPlaywrightPage,
  run,
  runCli,
};

if (require.main === module) {
  runCli(process.argv.slice(2)).then((code) => {
    process.exitCode = code;
  });
}
