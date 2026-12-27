import { runConformanceTests } from "@durable-streams/server-conformance-tests";
import { spawn } from "node:child_process";
import { resolve } from "node:path";
import { afterAll, beforeAll, vi } from "vitest";

const rootDir = resolve(import.meta.dirname, "..");
const isWindows = process.platform === "win32";
const gradlew = resolve(rootDir, isWindows ? "gradlew.bat" : "gradlew");

export function testServer(task, defaultUrl) {
  const baseUrl = process.env.STREAM_URL ?? defaultUrl;
  let server;

  beforeAll(async () => {
    if (!process.env.STREAM_URL) {
      const args = [task, "--configure-on-demand", "--no-daemon"];
      server = spawn(isWindows ? "cmd.exe" : gradlew, isWindows ? ["/c", gradlew, ...args] : args,
        { cwd: rootDir, stdio: "inherit", env: { ...process.env, DURABLE_STREAMS_TEST_POLL_SECONDS: "2" } });
    }
    for (let i = 0; i < 200; i++) {
      if (server && server.exitCode !== null) throw new Error(`${task} exited with ${server.exitCode}`);
      try {
        await fetch(baseUrl, { method: "HEAD" });
        return;
      } catch {
        await new Promise(resolve => setTimeout(resolve, 250));
      }
    }
    throw new Error(`Conformance server did not start at ${baseUrl}`);
  }, 80000);

  afterAll(async () => {
    if (!server || server.exitCode !== null) return;
    if (isWindows) {
      const killer = spawn("taskkill", ["/PID", String(server.pid), "/T", "/F"]);
      await new Promise(resolve => killer.once("exit", resolve));
    } else {
      server.kill("SIGTERM");
    }
  });

  // Some offset=now cases wait for the example servers' full 25-second poll.
  vi.setConfig({ testTimeout: 35000 });
  runConformanceTests({ baseUrl, longPollTimeoutMs: 30000 });
}
