---
name: duesdesk-data
description: Where DuesDesk keeps money, payment plans, calendar and texting logic, and the rules that stop money being counted twice. Use before changing Java code, saved data or totals in this repository.
---

# DuesDesk data and money rules

Java is in `DuesDesK-main/src/main/java/com/fraternity/dues`. `Store.java` and `DashboardController.java` have 2,500 to 3,000 lines each: `grep -n` for the method, then read that range.

## Where things are

| Subject | File |
| --- | --- |
| All saved data, every change to it, undo on a failed save | `Store` |
| Chapter-wide amounts: cash, collected, owed, collection rate, IHQ, bills | `Finances` (no saved state) |
| GreekBill PDF or CSV: reading, review, applying | `GreekBillPdfParser`, `GreekBillCsvParser`, `GreekBillImportService`, `Store.applyGreekBill` |
| Plan dates, scheduled / overdue / paid entries, what is due next | `PaymentPlans` (no saved state) |
| Dues, Calendar, Cash Flow, plan and reconciliation pages | `DashboardController` |
| Text conversations and replies | `TextMessage`, `Store.getTexts`, `Store.recordReply` |
| Who is in the text queue, `{firstName}` tokens, logging a text | `TextQueueService`, `TextQueueController` |
| Reminder texts, dry run, message log, `{{pay_links}}` templates | `SmsService` |
| Automated SMS (optional): the interface, Textbelt, its settings | `SmsProvider`, `TextbeltSmsProvider`, `SmsSettingsController` |
| Financial advisor: figures, reading a purchase from a message, conversation and AI client, offline answers, checks | `FinancialSnapshotService`, `PurchaseReader`, `AiAdvisorService`, `AdvisorSummary`, `AdvisorGuard` |
| The AI service every copy uses by default; it holds the key | `advisor-proxy/` (test with `node --test advisor-proxy/test/*.test.js`) |
| Taking names out of anything sent to an AI | `NameScrubber` |
| Encrypted keys and passwords, kept out of exports | `SecretFile`, used by `SmsCredentialStore`, `MailCredentialStore` and `AiCredentialStore` |
| Mobile Access: what is sent, when, and changes made on a phone | `MobileSnapshot`, `MobileSyncService`; the server and phone page are in `web/` |
| Matching deposits to members | `PaymentMatcher` |
| Venmo, Cash App, PayPal and Zelle links | `PaymentLinks` |
| Activity log wording | `ActivityRecorder`, `ActivityWebConfig` |

## Money

1. **Collected** comes only from payment history and ledger entries. **Scheduled** and **overdue** come only from what is still unpaid on installments. Never add the two from the same installment.
2. A paid calendar entry describes a payment that is already in that day's total. It adds nothing. `counted=false` marks one with no payment behind it (a discount, or an old save with no date).
3. Installments note what paid them in `receipts`. Every payment must go through `Store` so that `allocateInstallmentPayment` runs.
4. Marking an installment paid and later importing the same deposit must stay one payment. See `tiedToRecordedPayment` and `waitingDeposit`.
5. Never add up a chapter-wide amount in a controller or document. Use `Finances`, or add a method there; `AccountingRulesTest` checks that pages agree.
6. A payment above the balance becomes `creditBalance`, and the next charge uses it. A member never owes and has credit at once, and past due never exceeds what is owed. Change balances with `addToBalance`.
7. `paidThisMonth` is calculated from dated payments plus `paidUnlisted` (amounts marked paid with no payment). Don't set it directly.
8. An import never writes a balance over another. A higher one is added as a charge, a lower one as a payment or credit, and only for accounts ticked in the review.
9. Compare amounts with the `Money` helpers, not `==` or `>`.

## Financial advisor

- The AI only puts figures into words. If it needs a new number, calculate it in `FinancialSnapshotService` and describe the field in `AiAdvisorService.PROMPT`.
- Free text in the snapshot must go through `NameScrubber`. Never add a name, an ID, a transaction note or one person's balance.
- `AdvisorGuard` sorts numbers by field name. A new field that is not an amount of money needs its own case there.
- `advisor-proxy` only accepts instructions that start with the first line of `AiAdvisorService.PROMPT`. Copies already installed keep sending the old line, so don't change it.
- `AdvisorSummary` must be able to answer every question it suggests.

## Saved data

- It is one JSON file. Older files must keep loading: give new fields a default, leave them out of the file when empty (`@JsonInclude`), and put `@JsonIgnore` on calculated getters.
- The loader refuses unknown keys on purpose, so an unrelated file can't be imported as a backup. When you remove a saved field, make the loader skip it, as `RetiredSmsKeys` does.
- A change in `Store` updates memory, saves, and puts everything back if the save fails. Use `Store.change(record, () -> …)`, which does all of that, and test it with an unwritable path.
- Add new housekeeping fields to the ignored list in `ActivityRecorder`, or they appear in the activity log.
- Text dates: `lastRemindedAt` is set when a text really went out or the treasurer said so. A simulated text must not set it, and is not added to the conversation.
- `PlanCalendarTest` and `TextQueueServiceTest` show how to open a `Store` on a temporary file, reopen it, and load an old save.
