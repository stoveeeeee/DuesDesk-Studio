import { json, requireDesktop, route } from "@/lib/sync/http";
import { revokeSessions } from "@/lib/sync/store";

/** Desktop: unlinks every phone and cancels a code that is still showing. */
export const POST = route(async (request) => {
  const { syncId } = await requireDesktop(request);
  return json({ revoked: await revokeSessions(syncId) });
});
