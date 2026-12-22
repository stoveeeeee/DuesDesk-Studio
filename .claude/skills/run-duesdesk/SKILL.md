---
name: run-duesdesk
description: Start, test or screenshot DuesDesk with throwaway demo data. Use before running mvn, the app or Playwright in this repository, and to check that a change works.
---

# Run and test DuesDesk

One script does it all from any folder. It finds Java 25, uses a copy of the 50-member demo chapter (never the real data file), and prints only failures, so its output can be read whole.

```bash
D=.claude/skills/run-duesdesk/scripts/duesdesk.sh   # from the repository root
$D start            # http://127.0.0.1:8790 with fresh demo data; --keep keeps the data, to check a restart
$D unit PaymentPlanTest,StoreTest                  # leave the names out to run everything (about 20 s)
$D e2e plan-calendar-text-queue                    # leave the name out to run every spec, light and dark
$D shot /calendar /tmp/cal.png dark 1280x900 desktop
$D stop all
```

- **While working:** run the unit tests and the spec for what you changed. **Before committing:** run `unit` and `e2e` with no names. A full `e2e` run takes about two minutes.
- After editing a template or Java file, run `start --keep` again. The app serves `target/classes`, not `src`.
- `shot ... desktop` imitates the desktop window (square corners, no blur). It is still Chromium, not the JavaFX WebView, so say so when reporting.
- The app it starts cannot send a real text: Textbelt requests go to `127.0.0.1` on the app's port + 1000, where `sms-settings.spec.js` runs a stand-in server.
- Dates in the demo chapter stop at 25 Oct 2026, so its unpaid installments show as overdue. Specs add their own members with dates worked out from today.
- Specs live in `DuesDesK-main/e2e/tests`. Both themes run every test, so put `testInfo.project.name` in the names of anything a spec creates.
- A member shows up several times on `/` (roster row, off-screen groups, menus). Use `.member-row:not([data-roster-out])`, and remember the roster has pages.
- Every page load must finish without a `pageerror`. The specs check this in `afterEach`.
