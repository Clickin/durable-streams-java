import { runConformanceTests } from "@durable-streams/client-conformance-tests";
import { spawnSync } from "node:child_process";
import { dirname, resolve } from "node:path";
import process from "node:process";
import { fileURLToPath } from "node:url";
import { test } from "vitest";

const currentDir = dirname(fileURLToPath(import.meta.url));
const rootDir = resolve(currentDir, "..");

const isWindows = process.platform === "win32";
const gradlew = isWindows ? resolve(rootDir, "gradlew.bat") : resolve(rootDir, "gradlew");

process.chdir(rootDir);

const portEnv = process.env.CLIENT_CONFORMANCE_PORT;
const serverPort = portEnv ? Number(portEnv) : 4438;

test("client conformance tests", { timeout: 180000 }, async () => {
  const task = ":durable-streams-conformance-runner:clientAdapterJar";
  const build = isWindows
    ? spawnSync("cmd.exe", ["/c", gradlew, task], { stdio: "inherit" })
    : spawnSync(gradlew, [task], { stdio: "inherit" });
  if (build.status !== 0) throw build.error ?? new Error("Failed to build client adapter JAR");

  const jar = resolve(rootDir, "durable-streams-conformance-runner", "build", "libs", "client-adapter.jar");
  const result = await runConformanceTests({
    clientAdapter: "java",
    clientArgs: ["-jar", jar],
    serverPort,
    verbose: true,
  });
  if (result.failed > 0) throw new Error(`${result.failed} conformance test(s) failed`);
});
