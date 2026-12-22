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
| Plan dates, scheduled / overdue / paid entries, what is due next | `PaymentPlans` (no saved state) |
| Dues, Calendar, Cash Flow, plan and reconciliation pages | `DashboardController` |
| Who is in the text queue, `{firstName}` tokens, logging a text | `TextQueueService`, `TextQueueController` |
| Reminder texts, dry run, message log, `{{pay_links}}` templates | `SmsService` |
| Automated Bulk SMS (optional): the interface, Telnyx, its settings | `SmsProvider`, `TelnyxSmsProvider`, `SmsSettingsController` |
| Encrypted keys and passwords, kept out of exports | `SecretFile`, used by `SmsCredentialStore` and `MailCredentialStore` |
| Matching deposits to members | `PaymentMatcher` |
| Venmo, Cash App, PayPal and Zelle links | `PaymentLinks` |
| Activity log wording | `ActivityRecorder`, `ActivityWebConfig` |

## Money

1. **Collected** comes only from payment history and ledger entries. **Scheduled** and **overdue** come only from what is still unpaid on installments. Never add the two from the same installment.
2. A paid calendar entry describes a payment that is already in that day's total. It adds nothing. `counted=false` marks one with no payment behind it (a discount, or an old save with no date).
3. Installments note what paid them in `receipts`. Every payment must go through `Store` so that `allocateInstallmentPayment` runs.
4. Marking an installment paid and later importing the same deposit must stay one payment. See `tiedToRecordedPayment` and `waitingDeposit`.
5. Compare amounts with the `Money` helpers, not `==` or `>`.

## Saved data

- It is one JSON file. Older files must keep loading: give new fields a default, leave them out of the file when empty (`@JsonInclude`), and put `@JsonIgnore` on calculated getters.
- The loader refuses unknown keys on purpose, so an unrelated file can't be imported as a backup. When you remove a saved field, make the loader skip it, as `RetiredTwilioKeys` does.
- A change in `Store` updates memory, saves, and puts everything back if the save fails. Copy the pattern of a nearby method, including the restore, and test it with an unwritable path.
- Add new housekeeping fields to the ignored list in `ActivityRecorder`, or they appear in the activity log.
- Text dates: `lastRemindedAt` is set when a text really went out or the treasurer said so. A simulated text must not set it.
- `PlanCalendarTest` and `TextQueueServiceTest` show how to open a `Store` on a temporary file, reopen it, and load an old save.
