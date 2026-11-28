#!/usr/bin/env -S node --no-warnings=ExperimentalWarning
import { existsSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { spawn } from "node:child_process";

const rootDir = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const distEntry = resolve(rootDir, "dist/cli/main.js");
const srcEntry = resolve(rootDir, "src/cli/main.ts");
const tsxBin = resolve(rootDir, "node_modules/.bin/tsx");

if (existsSync(distEntry)) {
  const mod = await import(pathToFileURL(distEntry).href);
  await mod.runCli(process.argv.slice(2));
} else if (existsSync(tsxBin)) {
  const child = spawn(tsxBin, [srcEntry, ...process.argv.slice(2)], {
    stdio: "inherit",
    env: { ...process.env, NODE_NO_WARNINGS: "1" }
  });
  child.on("exit", (code) => process.exit(code ?? 0));
} else {
  console.error("myclaw is not built yet. Run `npm install && npm run build` first.");
  process.exit(1);
}
