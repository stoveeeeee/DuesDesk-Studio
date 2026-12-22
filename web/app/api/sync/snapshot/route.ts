import { json, MAX_SNAPSHOT_BYTES, readBody, requireDesktop, requirePhone, route, withSession } from "@/lib/sync/http";
import { readState, saveSnapshot } from "@/lib/sync/store";
import { readSnapshot } from "@/lib/sync/validate";

/** Desktop: replaces the chapter's snapshot. */
export const PUT = route(async (request) => {
  const { syncId } = await requireDesktop(request, { register: true });
  const snapshot = readSnapshot(await readBody(request, MAX_SNAPSHOT_BYTES));
  await saveSnapshot(syncId, snapshot);
  return json({ updatedAt: snapshot.updatedAt });
});

/** Phone or desktop: the latest snapshot and the phone changes the desktop has not taken yet. */
export const GET = route(async (request) => {
  if (request.headers.has("authorization")) {
    const { syncId } = await requireDesktop(request);
    return json(await readState(syncId));
  }
  const { syncId, token } = await requirePhone(request);
  return withSession(json(await readState(syncId)), token);
});
