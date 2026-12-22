import { HttpError, json, readBody, requireDesktop, requirePhone, requireSameOrigin, route } from "@/lib/sync/http";
import { appendAction, readActions, withinLimit } from "@/lib/sync/store";
import { readAction } from "@/lib/sync/validate";

/** Desktop: the phone changes it has not taken yet, oldest first. */
export const GET = route(async (request) => {
  const { syncId } = await requireDesktop(request);
  return json({ actions: await readActions(syncId) });
});

/** Phone: one change for the desktop to apply. Sending the same id again is safe. */
export const POST = route(async (request) => {
  requireSameOrigin(request);
  const { syncId } = await requirePhone(request);
  if (!(await withinLimit(`actions:${syncId}`, 120, 60))) throw new HttpError(429, "That's a lot of changes at once. Wait a minute.");
  const action = readAction(await readBody(request));
  if ((await appendAction(syncId, action)) === "full") {
    throw new HttpError(409, "Too many changes are waiting. Open DuesDesk on your laptop to save them.");
  }
  return json({ id: action.id, pending: true }, 202);
});
