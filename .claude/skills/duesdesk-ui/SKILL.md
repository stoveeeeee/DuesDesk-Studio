---
name: duesdesk-ui
description: DuesDesk's design system and shared page helpers. Use before changing any Thymeleaf template, style or page script in this repository.
---

# DuesDesk interface rules

Pages are Thymeleaf templates in `DuesDesK-main/src/main/resources/templates`, with Bootstrap 5 and plain JavaScript. There is no build step and no network at run time: libraries go in `static/vendor` with their license header.

`fragments.html` has over 4,000 lines. Search it with `grep -n`, never read it whole.

## Look

- **Shape:** the desktop window squares every corner (`html.desktop-webview *` in `fragments.html`) except classes on its exception list: anything containing `badge`, `.status-pill`, `.filter-pill`, `.seg-tab`, `.payment-count`. So a new pill needs one of those classes, and a card, button or input must not have one. In a browser the same cards are rounded; leave that as it is.
- **Numbers:** add `tabular-nums` (or, in CSS, `font-variant-numeric: tabular-nums`) to every amount, date and count.
- **Colors:** use the variables at the top of `fragments.html` (`--bg-surface`, `--bg-subtle`, `--text-primary`, `--text-muted`, `--border-subtle`, `--accent`, `--btn-primary-bg`, `--status-danger-text` and so on). Check light and dark.
- **Overrides:** the shared styles load after a page's own `<style>`. A page rule needs higher specificity to win, for example `.status-pill.badge-plan-paid`.
- **Motion:** only `transform` and `opacity`, and nothing under `prefers-reduced-motion`. The desktop window repaints everything on scroll, so no blur or large shadows there.
- **Friction:** save at once and confirm with a toast. Ask only when money or a member's standing is at stake, and prefer a second click on the same button to a dialog.

## Reuse before writing

| Need | Use |
| --- | --- |
| Toast | `duesDeskToast(message)` |
| Copy text (also works in the desktop window) | `duesDeskCopyText(text)` |
| Saving state on a button | `duesDeskSaveFlow(control, run, labels)` |
| Hover preview | `duesDeskPeek(config)`, returns a function that hides it |
| Themed dropdowns and number fields in HTML you inserted | `duesDeskEnhanceControls(root)`; then `duesDeskEnhance()` for avatars and small cents |
| Text someone | a button with `data-text-queue` and `data-member-id`, `data-resident-id`, `data-residents` or `data-installment-id`, or `duesDeskTextQueue.open(request, trigger)`; the page must include `text-queue :: drawer` |
| "Texted Dec 22" that updates by itself | `data-texted-for="<member or resident id>"` or `data-texted-installment="<id>"` |
| Status pill that can be changed | `fragments :: statusPill(m)` |

## Traps

- Bootstrap's dropdowns handle keys on `document`. To act on Escape or arrows first, listen on `window` in the capture phase.
- A `th:with` variable is not visible to `th:if` or `th:unless` on the same element. Put it on a parent.
- An `sms:` link must go through `window.desktopBridge.openExternal` when that exists. The WebView can't open it.
- Overlays must be listed in `overlayOpen()` in `fragments.html`, or page shortcuts fire behind them.
- Some tests check exact markup or script lines (`*TemplateTest`). Run `unit` after editing a template.
