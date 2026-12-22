import { json, requireDesktop, route } from "@/lib/sync/http";
import { countSessions } from "@/lib/sync/store";

/** Desktop: how many phones are linked, so it can tell when someone has used the code it is showing. */
export const GET = route(async (request) => {
  const { syncId } = await requireDesktop(request);
  return json({ phones: await countSessions(syncId) });
});
