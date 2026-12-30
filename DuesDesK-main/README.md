# DuesDesk

DuesDesk is a desktop finance and account-management app for fraternity and chapter treasurers. It brings member dues, house rent, payment activity, and collection reporting together in one place so officers can keep balances current and understand the chapter's cash position.

## What you can do

- **Manage member dues:** Maintain a chapter roster with member contact details, amounts owed, past-due balances, payment history, charges, and installment plans. Record payments and review individual account statements and receipts.
- **Change a member's status in two clicks:** Click the Member / Inactive / Alumni pill on the roster, in the member's profile or on their payment plan and pick the new one. It saves at once and the counts, filters and Needs attention list follow. You are only asked to confirm when someone who still owes money or has a running plan would leave the active roster.
- **Find anyone on the roster:** Type a name or phone number above the Dues table to search every page, not only the 25 members shown. The status buttons cover every page as well, and a search with no match says when someone is on another roster.
- **Run payment plans:** Click a member's plan pill to open the plan. Choose weekly, biweekly, monthly, every so many days, or your own dates; split the balance evenly or set each amount (a larger first payment, for example). Edit, pause, resume or cancel the unpaid part at any time without starting over. Installments also appear in Cash Flow under "Expected from payment plans". Recurring plans are labeled with how often they repeat, on screen and on the printed agreement.
- **See payment plans on the Calendar:** Every installment is on the Calendar & Bills page: outlined while it is scheduled, red once it is overdue, and green on the day it was paid. Each day shows what was collected and what is still scheduled or overdue, and the bar above the calendar narrows it to payment plans, paid, scheduled or overdue. Click an entry to see the member, plan, progress and amount, mark it paid, open the plan or text a reminder. An installment counts either as scheduled or as collected, never both. If you mark one paid and its deposit is imported later, confirming the deposit links it to that payment instead of recording it again.
- **Track house rent:** Manage residents, rooms, monthly rent, balances, and payments separately from member dues.
- **Review collections and finances:** See collection and cash-flow figures, explore metric history, see how much of the International Headquarters (IHQ) bill you have sent, and how much to set aside each month until it is due. **Finance > IHQ Payments** lists every payment, what is still owed after it and the plan for the rest; payments and the due date are also marked on the calendar.
- **Follow activity over time:** Use the calendar to review money in and out by date and record payments. The Cash Flow view combines dues payments and imported Venmo activity.
- **Import and reconcile data:** Upload GreekBill's Member Roster billing view as a PDF or CSV. DuesDesk compares it with your roster, shows every difference and changes only the accounts you tick, with one-click undo for 30 days. Also import Venmo statements to record completed transactions, and bank CSVs to review incoming deposits. Bank transactions are not applied to member balances until a member match is confirmed.
- **Text members with no setup:** **Text Member** on a row, or tick several members and choose **Text Selected Members**. The text queue fills in the message for each person and opens it in Messages (Phone Link on Windows), ready to send. You can also show a QR code and scan it with your phone, or copy the text. **Mark Sent & Next** moves down the list (Ctrl/Cmd+Enter does the same). Change the message for everyone with `{firstName}`, `{amountDue}`, `{nextDueDate}` and `{paymentLink}`. DuesDesk notes the date, shown as "Texted Dec 22" on the roster and the payment plan. It can't see whether you pressed send in Messages, so the date means you opened or marked the text.
- **See the conversation:** The text queue and each member's profile show what was sent and whether they replied. DuesDesk can't read your Messages app, so paste the reply or click **Mark replied**.
- **Ask before you spend:** On Financial Overview, ask the advisor in a chat, like "Can we spend $850 on rush shirts?" You get a straight answer, then can ask about splitting it, waiting, another amount, overdue dues, the IHQ bill or a chair's budget. There is nothing to set up, and it still answers when you're offline.
- **Automated SMS (optional):** Most chapters don't need this. To have DuesDesk send texts by itself, from the queue or on the reminder schedule, save a [Textbelt](https://textbelt.com) API key in Settings. Textbelt sells prepaid credits; Settings shows how many are left, and its Test Connection button checks the key without using one. Texts with payment links are only accepted once your key is [whitelisted](https://textbelt.com/whitelist). Until then, the text queue shows the text without its link and offers **Send without the link**. A text over 160 characters, or a shorter one with emojis, uses more than one credit. The credits left and about how many a reminder will use are shown where texts are sent, and the bell warns you when they run low (20 or fewer, or the number you set in Settings). Sending pauses briefly between texts and stops when the credits run out. Without a key, scheduled reminders are a dry run: they are written to the dispatch log and reach nobody.
- **Back up and move data:** Export a password-encrypted AES backup and import it on another computer. Importing a backup replaces the data currently in the app. On macOS and Windows you can also enable daily encrypted snapshots to a local iCloud Drive, OneDrive, Dropbox, or Google Drive folder; the automatic backup key is held in the macOS Keychain or protected by Windows Data Protection (DPAPI).
- **Prepare officer transitions and reports:** Generate an encrypted handoff ZIP with a one-page financial summary and setup instructions, an anonymous chapter meeting packet, and a social-clearance PDF or CSV that excludes balances.
- **Manage chair budgets:** Find chairs with color-coded cards, initials, filtering, and jump navigation. Edit names, budget caps, goals, and colors without losing activity, or delete a chair with confirmation. Record reimbursements and attach PDF, PNG or JPEG receipts.
- **Email reminders and payment links:** Next to anyone who owes money on Dues or Rent, open a pre-filled reminder in your email app, or copy it. Add the chapter's Venmo, Cash App, PayPal, or Zelle accounts in Settings and use `{{venmo_link}}` (or `{{pay_links}}`) in templates for a two-tap payment link with the amount and a matching note filled in.
- **Remember who pays for whom:** When confirming an imported deposit, tick "Remember this payer name" to have future payments from a parent or roommate suggested for that member. Bank deposits are still applied only after you confirm.
- **Payment plan agreements:** Generate a printable agreement for any member on installments, with the schedule, the late-fee and clearance policy, and signature lines.
- **Start a new semester:** Finance → Reports & Handoff can archive paid-up members who left, fold unpaid charges into one carryover balance, clear expired vouches, and start chair budgets fresh. A copy of the data is saved first, and payment history is kept.
- **Set dues policies:** Configure disabled-by-default late fees for itemized overdue charges and social-clearance criteria, including a balance tolerance, eligible payment plans, and expiring manual vouches.

## Typical uses

1. Add or import the chapter roster and review each member's balance.
2. Record payments, add charges or installments, and check who is past due.
3. Reconcile imported bank activity by confirming the correct member for each deposit.
4. Review collection rates and cash flow before making a spending decision.
5. Track resident rent separately, then send reminders to residents with balances due.
6. Export a backup when moving DuesDesk or safeguarding the chapter's records.
7. Configure cloud snapshots and dues policies in Settings. Use Finance → Reports & Handoff for handoff packages and chapter reports, and Finance → Chair Budgets for chair budgets and reimbursements.

## Using the dues dashboard

- **Layout:** The home page shows the summary stats, then **Needs attention**, then the member roster (the Member Dues Ledger). Bulk tools sit below the roster.
- **Bulk tools stay out of the way:** **Text members by status** (which opens the text queue) and **Create charges for selected members** start collapsed. Hover over one to preview it; it collapses again when the pointer leaves. Clicking or typing inside a tool keeps it open, even after you move to other parts of the page. Click the tool's title to open or close it manually.
- **Review keeps the ledger visible:** Needs attention Review links open the member ledger in full-screen mode, keep the column headers visible, and center and highlight the selected member.
- **You stay where you were:** After saving, deleting, muting, adding a charge, or any other action, the page reopens at the same scroll position, and the confirmation message appears just below the navigation bar. Changing the roster sort, paging through the roster, and switching calendar months also keep your place. Navigation links still open pages at the top.
- **Desktop window appearance:** In the desktop app, cards, buttons, and inputs use square corners, while status badges and pills stay rounded. The embedded browser redraws the whole window on every scroll step, and rounded corners roughly doubled the cost of each redraw, which made scrolling choppy.

## Backup and report details

Manual backup files use a password-derived AES-GCM key; keep the password separate from the file. Automatic snapshots work on macOS (key in the macOS Keychain) and Windows 10/11 (key protected by Windows Data Protection for your Windows account, stored under `%LOCALAPPDATA%\DuesDesk Data`). Settings can reveal the generated recovery password; record it separately so you can restore synced snapshots if the original computer is unavailable. Snapshots run daily at 2:00 AM, and also when DuesDesk starts or quits if no snapshot was written in the last 20 hours, so a laptop that sleeps overnight still gets a daily backup. Old snapshots beyond the retention period are pruned. Settings offers quick-pick buttons for the cloud-sync folders found on the computer.

Social clearance is based on the dues balance tolerance by default. If dues-only evaluation is disabled, rent counts for the resident linked to that member on the Rent page; residents nobody has linked yet are matched by name (ignoring case and extra spaces), and existing residents are linked automatically when the names match. An active payment plan with no overdue installments or a manual vouch through its expiration date can also clear a member. The exported list contains names and clearance states only.

Late fees are disabled by default and are applied once per itemized charge after its due date plus the configured grace period. The meeting packet estimates cash as opening cash plus imported ledger activity; enter upcoming bills in Settings. Chair receipts can be PDFs or PNG/JPEG photos of at most 5 MB each. PDFs are stored exactly as uploaded and open in the browser's viewer (or, in the desktop app, your computer's PDF viewer); photos wider than 1600 pixels are resized and saved as JPEGs so they stay legible without bloating the data file and handoff ZIP.

Every page works out its amounts the same way:

- **Cash on hand** is opening cash, plus dues payments, plus the rest of Cash Flow. Dismissed deposits are left out.
- **Collection rate** is what the roster has paid, out of that plus what it still owes.
- **Paid this month** comes from dated payments and starts again at $0 each month.
- **Credit** is money a member paid ahead. The next charge uses it. GreekBill's total is what everyone owes less their credit.
- **Cash available to spend** also sets aside the IHQ bill until you record it as paid to headquarters.

## How it works

DuesDesk is packaged as a Java desktop application. Its interface runs in an embedded browser window, while a local Spring Boot service handles the app's data and workflows. Application records are stored locally in a data file; exported backups contain sensitive information such as names, phone numbers, and balances, so store them securely. The Automated SMS key, the AI key and the mailbox app password are encrypted in their own files and are not included in data exports.

The project uses Maven and requires Java 25 to build and run.

`.claude/skills` holds short guides for working on DuesDesk with Claude Code: running and testing it with demo data, the design rules, and how money and saved data are handled. The script behind the first one works on its own too: `.claude/skills/run-duesdesk/scripts/duesdesk.sh`, from the repository root, lists its commands.

## What the financial advisor sends

Each question sends your words and a snapshot of totals to DuesDesk's AI service, which passes them to Google Gemini: cash, bills, the IHQ balance, plan payments due, the overdue total and head count, collection rate and chair budgets. **What the advisor sees** under the chat shows the snapshot.

Names DuesDesk knows (members, alumni, residents, payers and ticket buyers), phone numbers, emails, links and ID numbers are taken out of anything typed. A name DuesDesk has never seen can't be recognized, so leave those out of questions.

To keep everything on the computer, choose **Off** under Settings, Financial advisor. DuesDesk then answers by itself. You can also use your own Gemini, Groq or other key there.

DuesDesk does all the math. If the AI uses a figure that isn't in the snapshot, it gets one chance to correct it, then DuesDesk answers by itself.

The shared service is in [`advisor-proxy`](../advisor-proxy/README.md). `AI_ADVISOR_PROXY_URL` changes its address, and an empty value turns it off. A server install can use its own key with `AI_ADVISOR_API_KEY`, `AI_ADVISOR_ENDPOINT` and `AI_ADVISOR_MODEL`.

## Where data is stored

New installs keep their data in `~/Library/Application Support/DuesDesk` on macOS and `%LOCALAPPDATA%\DuesDesk Data` on Windows. Versions up to 1.1 used `%LOCALAPPDATA%\DuesDesk`, which the Windows installer empties on every update; the 1.2 installer copies that data to the new folder first, and the app copies it on its first start if the installer was not used. Installs that already have data in `~/.fraternity-dues` keep using it. Set the `STORE_FILE_PATH` environment variable to use a specific file.

## Running with Docker

The container runs the web service only (no desktop window). Build and start it with:

```
docker compose up -d --build
```

Then open <http://localhost:8080>. Data and the backup key are kept in the `duesdesk-data` volume (`/data` in the container), so they survive rebuilds. DuesDesk has no login, so `compose.yaml` publishes the port on `127.0.0.1` only; don't expose it to a network without adding authentication. To enable live SMS, set `SMS_SIMULATION_MODE=false` and `TEXTBELT_API_KEY` in your shell or a `.env` file next to `compose.yaml`.

## Updates

The installed app looks for a newer [release](https://github.com/stoveeeeee/DuesDesk-Studio/releases) shortly after it opens and every hour. It downloads the new version in the background and checks it against the fingerprint GitHub lists. Then a **New update available** bar appears at the top, also if you are in the middle of using DuesDesk. Nothing is installed until you choose **Update Now**, which closes DuesDesk, updates it and opens it again. **Later** hides the bar until you next open DuesDesk; the **Update** button at the top brings it back. **Settings > Updates** works like Windows Update: **Check for updates** scans, shows the download, and then offers **Install**. Your data stays where it is, and DuesDesk keeps a copy of it from before each update.

Versions up to 1.2.0 can't do this, so they need one last manual install. The portable Windows copy, and a Mac copy that isn't in Applications, link to the download instead.

To publish an update, push to `main`. `.github/workflows/release.yml` runs the unit tests, builds the installers, checks that they can start and update themselves, and publishes the release. If the tests or the Windows build fail, nothing is published. Mac installers are added to the release when they finish; if GitHub had no Mac free, **Re-run failed jobs** on that run in the Actions tab tries again. The last number of the version goes up by itself; for a bigger step, such as 1.3.0, raise the version in `pom.xml`. Pushes that only change this README or tests don't publish anything, and `[skip ci]` in the commit message holds a push back.

## Building installers

JavaFX native libraries are chosen for the computer that builds, so build each installer on its own OS:

- **macOS** (`.dmg`): `packaging/package-mac.sh`
- **Windows** (`.msi`, or `.exe` with `-Type exe`): `powershell -ExecutionPolicy Bypass -File packaging\package-windows.ps1` (requires the WiX Toolset)

Both run `mvn -Pjpackage -DskipTests clean package` and write to `target/installer`.
