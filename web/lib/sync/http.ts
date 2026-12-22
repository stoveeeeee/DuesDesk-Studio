import { NextResponse, type NextRequest } from "next/server";
import { DATA_TTL_SECONDS, desktopSecretMatches, isConfigured, registerDesktop, sessionSyncId, sha256, withinLimit } from "./store";
import { InvalidInput, isUuid } from "./validate";

/** "__Host-" makes the browser refuse the cookie unless it is Secure and belongs to this exact site. */
export const SESSION_COOKIE = "__Host-duesdesk-mobile";
export const MAX_SNAPSHOT_BYTES = 1024 * 1024;
const MAX_SMALL_BODY_BYTES = 64 * 1024;

/** An answer to send as it is. */
export class HttpError extends Error {
  readonly status: number;
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

export function json(body: unknown, status = 200): NextResponse {
  return NextResponse.json(body, { status, headers: { "Cache-Control": "private, no-store" } });
}

type Handler = (request: NextRequest) => Promise<NextResponse>;

export function route(handler: Handler): Handler {
  return async (request) => {
    try {
      if (!isConfigured()) throw new HttpError(503, "Phone sync is not set up yet.");
      return await handler(request);
    } catch (error) {
      if (error instanceof HttpError) return json({ error: error.message }, error.status);
      if (error instanceof InvalidInput) return json({ error: error.message }, 400);
      // The name only: a message from Redis can repeat the command, and with it a member's data.
      console.error("sync request failed:", request.method, request.nextUrl.pathname, error instanceof Error ? error.name : "unknown");
      return json({ error: "Sync is having trouble. Try again in a moment." }, 500);
    }
  };
}

export async function readBody(request: NextRequest, maxBytes = MAX_SMALL_BODY_BYTES): Promise<unknown> {
  if (!/^application\/json\b/i.test(request.headers.get("content-type") ?? "")) throw new HttpError(415, "Send JSON.");
  const tooLarge = new HttpError(413, `That is larger than ${Math.round(maxBytes / 1024)} KB.`);
  if (Number(request.headers.get("content-length") ?? 0) > maxBytes) throw tooLarge;
  const chunks: Uint8Array[] = [];
  let size = 0;
  const reader = request.body?.getReader();
  for (let part = await reader?.read(); part && !part.done; part = await reader?.read()) {
    size += part.value.byteLength;
    if (size > maxBytes) {
      await reader?.cancel();
      throw tooLarge;
    }
    chunks.push(part.value);
  }
  try {
    return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(Buffer.concat(chunks))) as unknown;
  } catch {
    throw new HttpError(400, "That is not valid JSON.");
  }
}

/** The caller's address, hashed. An IPv6 home or phone owns a whole /64, so that part is what counts. */
export function callerKey(request: NextRequest): string {
  const forwarded = request.headers.get("x-real-ip") ?? request.headers.get("x-forwarded-for")?.split(",")[0] ?? "unknown";
  const address = forwarded.trim();
  return sha256(address.includes(":") && !address.includes(".") ? address.split(":").slice(0, 4).join(":") : address).slice(0, 24);
}

/**
 * The desktop sends its sync id in X-DuesDesk-Sync-Id and its secret as a bearer token. A new desktop is
 * registered by its first snapshot or pairing code (`register`); after that only the same secret is accepted.
 */
export async function requireDesktop(request: NextRequest, options: { register?: boolean } = {}): Promise<{ syncId: string; syncSecret: string }> {
  const refused = new HttpError(401, "This desktop is not recognized.");
  const syncSecret = /^Bearer ([A-Za-z0-9_-]{43}|[0-9a-f]{64})$/i.exec(request.headers.get("authorization") ?? "")?.[1];
  const syncId = request.headers.get("x-duesdesk-sync-id")?.toLowerCase();
  if (!syncSecret || !isUuid(syncId)) throw refused;
  const match = await desktopSecretMatches(syncId, syncSecret);
  if (match === true) return { syncId, syncSecret };
  if (match === false || !options.register) throw refused;
  if (!(await withinLimit(`register:${callerKey(request)}`, 30, 24 * 60 * 60))) throw new HttpError(429, "Too many new desktops from this network today.");
  if (!(await registerDesktop(syncId, syncSecret))) throw refused;
  return { syncId, syncSecret };
}

export async function requirePhone(request: NextRequest): Promise<{ syncId: string; token: string }> {
  const token = request.cookies.get(SESSION_COOKIE)?.value;
  const syncId = token ? await sessionSyncId(token) : null;
  if (!token || !syncId) throw new HttpError(401, "This phone is not linked.");
  return { syncId, token };
}

/** SameSite=Lax already keeps other sites out; this also refuses a post from another subdomain. */
export function requireSameOrigin(request: NextRequest): void {
  const origin = request.headers.get("origin");
  if (origin !== null && URL.parse(origin)?.host !== request.headers.get("host")) throw new HttpError(403, "Open DuesDesk Mobile to do that.");
}

export function withSession(response: NextResponse, token: string): NextResponse {
  response.cookies.set(SESSION_COOKIE, token, { httpOnly: true, secure: true, sameSite: "lax", path: "/", maxAge: DATA_TTL_SECONDS });
  return response;
}
