import { callerKey, HttpError, json, readBody, requireSameOrigin, route, withSession } from "@/lib/sync/http";
import { claimPairing, giveBack, PAIR_TTL_SECONDS, withinLimit } from "@/lib/sync/store";
import { readCode } from "@/lib/sync/validate";

const WRONG_CODE = "That code is wrong or has expired. Get a new one from DuesDesk on your laptop.";

/** Phone: trades a code for a session cookie. Six digits can be guessed, so wrong codes are counted per network and overall. */
export const POST = route(async (request) => {
  requireSameOrigin(request);
  const code = readCode(await readBody(request));
  const mine = `claim:${callerKey(request)}`;
  const everyone = "claim:everyone";
  // Counted before the check, so guesses sent at the same moment can't slip through together.
  if (!(await withinLimit(mine, 10, PAIR_TTL_SECONDS)) || !(await withinLimit(everyone, 500, PAIR_TTL_SECONDS))) {
    throw new HttpError(429, "Too many tries. Wait ten minutes, then get a new code.");
  }
  const token = code === null ? null : await claimPairing(code);
  if (token === null) throw new HttpError(401, WRONG_CODE);
  await Promise.all([giveBack(mine), giveBack(everyone)]);
  return withSession(json({ paired: true }), token);
});
