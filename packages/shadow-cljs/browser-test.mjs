#!/usr/bin/env node
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import mod from "./browser-test.js";

export const {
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
} = mod;

export default mod;

function isDirectRun() {
  if (!process.argv[1]) return false;
  try {
    return (
      fs.realpathSync(path.resolve(process.argv[1])) ===
      fs.realpathSync(fileURLToPath(import.meta.url))
    );
  } catch {
    return false;
  }
}

if (isDirectRun()) {
  runCli(process.argv.slice(2)).then((code) => {
    process.exitCode = code;
  });
}
