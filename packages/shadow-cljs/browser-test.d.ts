import type * as http from "node:http";

export class RunnerError extends Error {
  constructor(message: string);
}

export const MIME_TYPES: Record<string, string>;
export const USAGE: string;

export interface ConsoleMessage {
  type: string;
  text: string;
}

export interface BrowserTestOptions {
  target: string;
  test?: string | string[] | null;
  filter?: string | string[] | null;
  json?: boolean;
  console?: boolean;
  driver?: "auto" | "playwright" | "cdp";
  browser?: "chromium" | "firefox" | "webkit";
  executablePath?: string | null;
  headless?: boolean;
  timeout?: number;
  readyTimeout?: number;
  launchOptions?: Record<string, unknown>;
  page?: any;
  setupPage?: (page: any) => void | Promise<void>;
  onConsole?: (msg: ConsoleMessage) => void;
  onPageError?: (err: Error) => void;
}

export interface ParsedArgs extends Omit<BrowserTestOptions, "target"> {
  target: string | null;
  help: boolean;
}

export interface BrowserTestReport {
  status: "passed" | "failed" | "idle" | "running" | string;
  summary: Record<string, number>;
  run?: Record<string, unknown>;
  namespaceErrors?: unknown[];
  tests: unknown[];
}

export interface BrowserTestResult {
  status: "passed" | "failed" | "idle" | string;
  exitCode: 0 | 1 | 2;
  report: BrowserTestReport;
  text: string;
  pageErrors: string[];
}

export interface ServedDir {
  server: http.Server;
  port: number;
  url: string;
  close(): Promise<void>;
}

export function parseArgs(
  argv: string[],
  defaults?: Partial<ParsedArgs>
): ParsedArgs;

export function buildTestUrl(
  baseUrl: string,
  opts?: { test?: string | string[] | null; filter?: string | string[] | null }
): string;

export function serveDir(
  dir: string,
  opts?: { host?: string; port?: number }
): Promise<ServedDir>;

export function findChrome(explicitPath?: string | null): string | null;

export function loadPlaywright(): Promise<{ playwright: any; name: string } | null>;

export function runOnPlaywrightPage(
  page: any,
  url: string,
  opts?: Pick<
    BrowserTestOptions,
    "timeout" | "readyTimeout" | "console" | "onConsole" | "onPageError"
  >
): Promise<BrowserTestResult>;

export function run(opts: BrowserTestOptions): Promise<BrowserTestResult>;

export function runCli(
  argv?: string[],
  defaults?: Partial<ParsedArgs>
): Promise<number>;
