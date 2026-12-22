import { HttpError, json, requireDesktop, route } from "@/lib/sync/http";
import { PAIR_TTL_SECONDS, startPairing, withinLimit } from "@/lib/sync/store";

/** Desktop: a new 6-digit code, good once and for ten minutes. It replaces the one before it. */
export const POST = route(async (request) => {
  const { syncId, syncSecret } = await requireDesktop(request, { register: true });
  if (!(await withinLimit(`start:${syncId}`, 20, PAIR_TTL_SECONDS))) throw new HttpError(429, "Too many codes. Wait ten minutes.");
  return json(await startPairing(syncId, syncSecret));
});
