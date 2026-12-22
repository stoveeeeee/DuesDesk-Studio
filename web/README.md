# DuesDesk Mobile

The phone page at `/mobile` and the sync service at `/api/sync`, written as Next.js 15 routes for the duesdeskapp.com website. A treasurer opens the page on any phone, types a 6-digit code (or scans a QR code) from DuesDesk on the laptop, and sees the chapter's last sync even when the laptop is closed. There are no accounts.

The desktop side is `MobileSyncService` in `DuesDesK-main`, under Settings, Mobile Access.

## Add it to the website

1. Copy these into the website's source, at the same paths: `app/mobile`, `app/api/sync`, `components/mobile`, `lib/mobile`, `lib/sync`, `public/mobile`. Leave this folder's `app/layout.tsx`, `next.config.ts` and `package.json` behind: they only stand in for the website's own.
2. Run `npm install @upstash/redis@1.41.1`.
3. In Vercel, open the website's project, then Storage, and connect an Upstash Redis database. It sets `KV_REST_API_URL` and `KV_REST_API_TOKEN`, which `Redis.fromEnv()` reads. `UPSTASH_REDIS_REST_URL` and `UPSTASH_REDIS_REST_TOKEN` work too.
4. Deploy. Before step 3 is done, every sync request answers 503.

The website's `NEXT_EXPORT=1` static build can't include the sync service, because a static site can't answer requests.

## What the desktop does

Every desktop request carries both headers. The first snapshot or pairing code registers a new desktop; after that only the same secret is accepted.

```
Authorization: Bearer <syncSecret>     32 random bytes, as base64url (43 characters) or hex (64)
X-DuesDesk-Sync-Id: <syncId>           a UUID
```

| Request | Who | Body | Answer |
| --- | --- | --- | --- |
| `PUT /api/sync/snapshot` | desktop | a snapshot, up to 1 MB | `{updatedAt}` |
| `GET /api/sync/snapshot` | phone, desktop | | `{snapshot, actions}` |
| `DELETE /api/sync/snapshot` | desktop | | `{deleted}`: unlinks every phone and deletes everything kept for the chapter |
| `POST /api/sync/pair/start` | desktop | | `{code, expiresAt}` |
| `POST /api/sync/pair/claim` | phone | `{code}` | a session cookie, for 90 days from the last visit |
| `POST /api/sync/pair/revoke` | desktop | | `{revoked}`: how many phones were unlinked |
| `GET /api/sync/pair/status` | desktop | | `{phones}`: how many are linked |
| `GET /api/sync/actions` | desktop | | `{actions}`: only the changes waiting, for the check it makes every minute |
| `POST /api/sync/actions` | phone | one action | `202` |
| `POST /api/sync/actions/ack` | desktop | `{actionIds}` | `{removed}` |

The QR code is the address `https://duesdeskapp.com/mobile?code=482910`. The bare domain redirects to `www.duesdeskapp.com`; the desktop follows that one step, and no other redirect, with its secret.

**To sync:** `GET` the `actions`, apply them to the local file in order, `PUT` the new snapshot, and only then `ack`. In any other order a phone can briefly show the old amounts again. Skip an action that no longer fits, such as an installment that is already paid, and acknowledge it too.

### Snapshot

`lib/sync/types.ts` has every field. Amounts are whole cents. Fields that are not listed there are dropped before anything is stored, so phone numbers and email addresses never reach the database.

| Field | On the desktop |
| --- | --- |
| `summary.cashOnHandCents`, `summary.ihq` | `Finances.cashOnHand`, `Finances.ihqProgress` |
| `members[].status` | `Member.getMembershipStatus()`: `Member`, `Inactive` or `Alumni` |
| `members[].balanceCents`, `overdueCents` | `getTotalOwed()`, `getPastDueBalance()` |
| `paymentPlans[].installments[]` | `PaymentPlans.current(member)`; `overdue` is `PaymentPlans.isOverdue` |
| `socialClearance[].cleared` | `Store.isSociallyCleared(member)` |

`summary.overdueCents` must be the sum of `members[].overdueCents`, so the two never disagree on the page.

### Actions

| `type` | `payload` | On the desktop |
| --- | --- | --- |
| `MARK_PAYMENT_PAID` | `memberId`, `installmentId`, `paidOn` | `Store.settleInstallment`, which uses a deposit that is waiting to be matched when there is one |
| `UPDATE_MEMBER_STATUS` | `memberId`, `status` | the roster status |
| `ADD_MEMBER_NOTE` | `memberId`, `note` | `Store.addMemberNote`, in the change history |

Until the desktop takes an action, the page shows its effect with a "Pending desktop sync" pill, following the desktop's rule that a payment comes off what is overdue first. Cash on hand, the IHQ bill and clearance stay as the desktop last reported them.

## Safety

- Only hashes of the desktop's secret and the phone's token are stored. **The snapshot itself is not end-to-end encrypted:** member names and balances sit in the Redis database, and anyone who can open that database can read them. Snapshots, actions and sessions expire after 90 days.
- A code works once, for ten minutes. A network gets 10 wrong codes per ten minutes, and all networks together 500, because six digits can be guessed.
- Logs hold the request's path and the kind of error, never its content.

## Test

`redis-server` must be installed, and Playwright for the page tests. The tests run the built app against a real Redis and made-up members.

```bash
npm install
npm run build
npm test
```
