// Starts what the tests need: a real Redis, Upstash's REST interface in front of it, and the built app.
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import http from "node:http";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const WEB = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

/** Reads one RESP reply. Returns [value, next offset], or null when more bytes are needed. */
function parse(buffer, at = 0) {
  const end = buffer.indexOf("\r\n", at);
  if (end < 0) return null;
  const line = buffer.toString("utf8", at + 1, end);
  const kind = String.fromCharCode(buffer[at]);
  let next = end + 2;
  if (kind === "+") return [line, next];
  if (kind === "-") return [new Error(line), next];
  if (kind === ":") return [Number(line), next];
  const size = Number(line);
  if (size < 0) return [null, next];
  if (kind === "$") return buffer.length < next + size + 2 ? null : [buffer.toString("utf8", next, next + size), next + size + 2];
  const items = [];
  for (let i = 0; i < size; i++) {
    const item = parse(buffer, next);
    if (!item) return null;
    items.push(item[0]);
    next = item[1];
  }
  return [items, next];
}

function connect(port) {
  const socket = net.connect(port, "127.0.0.1");
  const waiting = [];
  let buffer = Buffer.alloc(0);
  socket.on("data", (data) => {
    buffer = Buffer.concat([buffer, data]);
    for (let reply = parse(buffer); reply; reply = parse(buffer)) {
      buffer = buffer.subarray(reply[1]);
      waiting.shift()(reply[0]);
    }
  });
  /** Commands sent in one call stay next to each other, so MULTI ... EXEC can't be interleaved. */
  const send = (commands) =>
    Promise.all(
      commands.map((command) => {
        const parts = command.map((part) => Buffer.from(String(part)));
        socket.write(Buffer.concat([Buffer.from(`*${parts.length}\r\n`), ...parts.flatMap((part) => [Buffer.from(`$${part.length}\r\n`), part, Buffer.from("\r\n")])]));
        return new Promise((resolve) => waiting.push(resolve));
      }),
    );
  return { socket, send };
}

const answer = (value) => (value instanceof Error ? { error: value.message } : { result: value });

async function until(check, what) {
  for (let i = 0; i < 200; i++) {
    if (await check().catch(() => false)) return;
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  throw new Error(`${what} did not start`);
}

export async function start(port) {
  const folder = mkdtempSync(path.join(os.tmpdir(), "duesdesk-sync-"));
  const [redisPort, restPort] = [port + 1, port + 2];
  const redisProcess = spawn("redis-server", ["--port", redisPort, "--bind", "127.0.0.1", "--save", "", "--dir", folder], { stdio: "ignore" });
  await until(() => new Promise((resolve, reject) => net.connect(redisPort, "127.0.0.1").on("connect", function () { this.destroy(); resolve(true); }).on("error", reject)), "Redis");
  const redis = connect(redisPort);

  const rest = http.createServer(async (request, response) => {
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    if (request.headers.authorization !== "Bearer test-token") return response.writeHead(401).end('{"error":"WRONGPASS"}');
    const body = JSON.parse(Buffer.concat(chunks).toString());
    let result;
    if (request.url === "/multi-exec") result = (await redis.send([["MULTI"], ...body, ["EXEC"]])).at(-1).map(answer);
    else if (request.url === "/pipeline") result = (await redis.send(body)).map(answer);
    else [result] = (await redis.send([body])).map(answer);
    response.writeHead(result.error ? 400 : 200, { "content-type": "application/json" }).end(JSON.stringify(result));
  });
  await new Promise((resolve) => rest.listen(restPort, "127.0.0.1", resolve));

  const base = `http://localhost:${port}`;
  let log = "";
  const app = spawn(process.execPath, [path.join(WEB, "node_modules/next/dist/bin/next"), "start", "-p", String(port)], {
    cwd: WEB,
    env: { ...process.env, KV_REST_API_URL: `http://127.0.0.1:${restPort}`, KV_REST_API_TOKEN: "test-token", UPSTASH_REDIS_REST_URL: "", UPSTASH_REDIS_REST_TOKEN: "", NO_PROXY: "localhost,127.0.0.1" },
  });
  for (const stream of [app.stdout, app.stderr]) stream.on("data", (data) => (log += data));
  await until(async () => (await fetch(`${base}/mobile`)).ok, "The app");

  return {
    base,
    redis: async (...command) => {
      const [reply] = await redis.send([command]);
      if (reply instanceof Error) throw reply;
      return reply;
    },
    log: () => log,
    stop: () => {
      app.kill();
      rest.close();
      rest.closeAllConnections();
      redis.socket.destroy();
      redisProcess.kill();
      rmSync(folder, { recursive: true, force: true });
    },
  };
}
