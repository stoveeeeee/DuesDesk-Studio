import { json, readBody, requireDesktop, route } from "@/lib/sync/http";
import { removeActions } from "@/lib/sync/store";
import { readActionIds } from "@/lib/sync/validate";

/** Desktop: these changes are saved in the local file, so they no longer wait. Unknown ids are ignored. */
export const POST = route(async (request) => {
  const { syncId } = await requireDesktop(request);
  return json({ removed: await removeActions(syncId, readActionIds(await readBody(request))) });
});
