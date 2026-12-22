import { createHash, randomBytes, randomInt, timingSafeEqual } from "node:crypto";
import { Redis } from "@upstash/redis";
import type { MobileAction, Snapshot, SyncState } from "./types";

const DAY = 24 * 60 * 60;
export const DATA_TTL_SECONDS = 90 * DAY;
export const PAIR_TTL_SECONDS = 10 * 60;
const MAX_WAITING_ACTIONS = 1000;

const keys = {
  auth: (syncId: string) => `sync:auth:${syncId}`,
  pair: (code: string) => `sync:pair:${code}`,
  /** The code a desktop is showing now, so a newer code or an unlink cancels it. */
  currentPair: (syncId: string) => `sync:pair-current:${syncId}`,
  session: (tokenHash: string) => `sync:session:${tokenHash}`,
  /** Which sessions belong to a desktop, so it can unlink them all. */
  sessions: (syncId: string) => `sync:sessions:${syncId}`,
  snapshot: (syncId: string) => `sync:snapshot:${syncId}`,
  actions: (syncId: string) => `sync:actions:${syncId}`,
  /** Actions already accepted, so a phone that retries never records one twice, even after the laptop took it. */
  acceptedActions: (syncId: string) => `sync:action-ids:${syncId}`,
  limit: (name: string) => `sync:limit:${name}`,
} as const;

export function isConfigured(): boolean {
  return Boolean(
    (process.env["UPSTASH_REDIS_REST_URL"] || process.env["KV_REST_API_URL"]) &&
      (process.env["UPSTASH_REDIS_REST_TOKEN"] || process.env["KV_REST_API_TOKEN"]),
  );
}

let client: Redis | undefined;
/** Values stay plain strings: a list entry can only be removed by its exact text. */
function redis(): Redis {
  return (client ??= Redis.fromEnv({ automaticDeserialization: false, enableTelemetry: false }));
}

export function sha256(value: string): string {
  return createHash("sha256").update(value).digest("hex");
}

function sameHash(a: string, b: string): boolean {
  const left = Buffer.from(a);
  const right = Buffer.from(b);
  return left.length === right.length && timingSafeEqual(left, right);
}

/** Counts one use and says whether it is within the limit. */
export async function withinLimit(name: string, max: number, windowSeconds: number): Promise<boolean> {
  const key = keys.limit(name);
  const [, count] = await redis().multi().set(key, 0, { ex: windowSeconds, nx: true }).incr(key).exec<[unknown, number]>();
  return Number(count) <= max;
}

export async function giveBack(name: string): Promise<void> {
  await redis().decr(keys.limit(name));
}

export async function desktopSecretMatches(syncId: string, syncSecret: string): Promise<boolean | "unknown"> {
  const stored = await redis().get<string>(keys.auth(syncId));
  return stored === null ? "unknown" : sameHash(stored, sha256(syncSecret));
}

/** The first request from a new desktop records its secret. Only one of two at the same moment can win. */
export async function registerDesktop(syncId: string, syncSecret: string): Promise<boolean> {
  await redis().set(keys.auth(syncId), sha256(syncSecret), { nx: true });
  return (await desktopSecretMatches(syncId, syncSecret)) === true;
}

async function cancelCurrentCode(syncId: string): Promise<void> {
  const code = await redis().getdel<string>(keys.currentPair(syncId));
  if (code === null) return;
  const entry = await redis().get<string>(keys.pair(code));
  if (entry !== null && (JSON.parse(entry) as PairEntry).syncId === syncId) await redis().del(keys.pair(code));
}

interface PairEntry {
  readonly syncId: string;
  readonly syncSecretHash: string;
}

export async function startPairing(syncId: string, syncSecret: string): Promise<{ code: string; expiresAt: string }> {
  await cancelCurrentCode(syncId);
  const entry: PairEntry = { syncId, syncSecretHash: sha256(syncSecret) };
  for (let attempt = 0; attempt < 10; attempt++) {
    const code = String(randomInt(1_000_000)).padStart(6, "0");
    const expiresAt = new Date(Date.now() + PAIR_TTL_SECONDS * 1000).toISOString();
    const saved = await redis().set(keys.pair(code), JSON.stringify(entry), { nx: true, ex: PAIR_TTL_SECONDS });
    if (saved === null) continue; // Another chapter is showing this code right now.
    await redis().set(keys.currentPair(syncId), code, { ex: PAIR_TTL_SECONDS });
    return { code, expiresAt };
  }
  throw new Error("No free pairing code");
}

/** Reads and deletes the code in one step, so two phones can't both use it. Returns the new session's token. */
export async function claimPairing(code: string): Promise<string | null> {
  const stored = await redis().getdel<string>(keys.pair(code));
  if (stored === null) return null;
  const { syncId, syncSecretHash } = JSON.parse(stored) as PairEntry;
  if ((await redis().get<string>(keys.auth(syncId))) !== syncSecretHash) return null;
  const token = randomBytes(32).toString("base64url");
  const tokenHash = sha256(token);
  await redis()
    .multi()
    .del(keys.currentPair(syncId))
    .set(keys.session(tokenHash), syncId, { ex: DATA_TTL_SECONDS })
    .sadd(keys.sessions(syncId), tokenHash)
    .expire(keys.sessions(syncId), DATA_TTL_SECONDS)
    .exec();
  return token;
}

export async function revokeSessions(syncId: string): Promise<number> {
  await cancelCurrentCode(syncId);
  const hashes = await redis().smembers<string[]>(keys.sessions(syncId));
  if (hashes.length === 0) return 0;
  const results = await redis()
    .multi()
    .del(...hashes.map(keys.session))
    .srem(keys.sessions(syncId), ...hashes)
    .exec<[number, number]>();
  return Number(results[0]);
}

export async function countSessions(syncId: string): Promise<number> {
  const hashes = await redis().smembers<string[]>(keys.sessions(syncId));
  return hashes.length === 0 ? 0 : redis().exists(...hashes.map(keys.session));
}

/** Deletes everything kept for a desktop. Its secret goes last, so a delete that is cut short can be repeated. */
export async function forgetDesktop(syncId: string): Promise<void> {
  await revokeSessions(syncId);
  await redis().multi().del(keys.snapshot(syncId), keys.actions(syncId), keys.acceptedActions(syncId), keys.sessions(syncId)).del(keys.auth(syncId)).exec();
}

/** Finds the phone's chapter and starts its 90 days again. */
export async function sessionSyncId(token: string): Promise<string | null> {
  const syncId = await redis().getex<string>(keys.session(sha256(token)), { ex: DATA_TTL_SECONDS });
  if (syncId !== null) await redis().expire(keys.sessions(syncId), DATA_TTL_SECONDS);
  return syncId;
}

export async function saveSnapshot(syncId: string, snapshot: Snapshot): Promise<void> {
  await redis().set(keys.snapshot(syncId), JSON.stringify(snapshot), { ex: DATA_TTL_SECONDS });
}

export async function readState(syncId: string): Promise<SyncState> {
  // One transaction: a snapshot is never paired with a list of actions from a different moment.
  const [snapshot, actions] = await redis()
    .multi()
    .get<string>(keys.snapshot(syncId))
    .lrange<string>(keys.actions(syncId), 0, -1)
    .exec<[string | null, string[]]>();
  return {
    snapshot: snapshot === null ? null : (JSON.parse(snapshot) as Snapshot),
    actions: actions.map((raw) => JSON.parse(raw) as MobileAction),
  };
}

/** Only what phones changed. The desktop asks every minute, so this is one small read. */
export async function readActions(syncId: string): Promise<MobileAction[]> {
  return (await redis().lrange<string>(keys.actions(syncId), 0, -1)).map((raw) => JSON.parse(raw) as MobileAction);
}

const APPEND_ONCE = `
if redis.call("SISMEMBER", KEYS[2], ARGV[1]) == 1 then return 0 end
if redis.call("LLEN", KEYS[1]) >= tonumber(ARGV[3]) then return -1 end
redis.call("RPUSH", KEYS[1], ARGV[2])
redis.call("SADD", KEYS[2], ARGV[1])
redis.call("EXPIRE", KEYS[1], ARGV[4])
redis.call("EXPIRE", KEYS[2], ARGV[4])
return 1`;

export async function appendAction(syncId: string, action: MobileAction): Promise<"added" | "already-there" | "full"> {
  const result = await redis().eval<string[], number>(
    APPEND_ONCE,
    [keys.actions(syncId), keys.acceptedActions(syncId)],
    [action.id, JSON.stringify(action), String(MAX_WAITING_ACTIONS), String(DATA_TTL_SECONDS)],
  );
  return Number(result) === 1 ? "added" : Number(result) === 0 ? "already-there" : "full";
}

export async function removeActions(syncId: string, actionIds: readonly string[]): Promise<number> {
  const done = new Set(actionIds);
  const waiting = await redis().lrange<string>(keys.actions(syncId), 0, -1);
  const finished = waiting.filter((raw) => done.has((JSON.parse(raw) as MobileAction).id));
  if (finished.length === 0) return 0;
  const transaction = redis().multi();
  for (const raw of finished) transaction.lrem(keys.actions(syncId), 1, raw);
  return (await transaction.exec<number[]>()).reduce((sum, count) => sum + Number(count), 0);
}
