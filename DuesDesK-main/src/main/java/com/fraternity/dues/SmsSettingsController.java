package com.fraternity.dues;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/** The optional Automated SMS connection on the Settings page. */
@Controller
public class SmsSettingsController {
    private static final String SETTINGS = "redirect:/settings#messaging";

    /** {@code live} without {@code saved} means the connection comes from the server's environment. */
    public record Status(boolean saved, boolean enabled, boolean live, SmsProvider.Quota quota, String storeName, boolean retired) {}

    private final SmsCredentialStore credentials;
    private final SmsProvider provider;
    private final Store store;

    public SmsSettingsController(SmsCredentialStore credentials, SmsProvider provider, Store store) {
        this.credentials = credentials;
        this.provider = provider;
        this.store = store;
    }

    Status status() {
        SmsCredentialStore.Connection saved = credentials.connection();
        return new Status(saved != null, saved != null && saved.enabled(), provider.isConfigured(), provider.lastQuota(),
                credentials.storeName(), credentials.hasRetiredFiles());
    }

    /** Adds {@link #status()} to the Settings page, which DashboardController renders. */
    @ControllerAdvice
    static class SettingsPage {
        private final SmsSettingsController controller;

        SettingsPage(SmsSettingsController controller) {
            this.controller = controller;
        }

        @ModelAttribute
        void addSmsStatus(Model model, HttpServletRequest request) {
            if ("/settings".equals(request.getRequestURI())) model.addAttribute("sms", controller.status());
        }
    }

    @PostMapping("/settings/sms")
    public synchronized String save(@RequestParam(defaultValue = "") String apiKey, @RequestParam(defaultValue = "false") boolean enabled,
                                    @RequestParam(required = false) Integer lowCredits, RedirectAttributes redirect) {
        String key = apiKey.trim();
        if (key.isEmpty() && credentials.connection() == null) return back(redirect, "Enter your Textbelt API key.");
        if (!key.isEmpty() && !key.matches("[\\x21-\\x7E]{8,256}")) return back(redirect, "That doesn't look like an API key. Copy it again from Textbelt.");
        if (key.endsWith(TextbeltSmsProvider.TEST_ENDING)) return back(redirect, "Enter the key without _test. DuesDesk adds that itself when you test the connection.");
        if (lowCredits != null && !saveLowCredits(lowCredits)) return back(redirect, "The low-credit warning could not be saved. Check the application log.");
        try {
            credentials.save(key.isEmpty() ? null : key.toCharArray(), enabled);
            if (!key.isEmpty()) provider.forgetQuota();
        } catch (Exception e) {
            LoggerFactory.getLogger(SmsSettingsController.class).error("Could not save the SMS connection", e);
            return back(redirect, "The API key could not be saved securely on this computer: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return back(redirect, enabled ? "Automated SMS is on. Click Test Connection to check it."
                : "Saved. Automated SMS is off.");
    }

    private boolean saveLowCredits(int lowCredits) {
        synchronized (store) {
            AppSettings settings = store.getSettings();
            Integer previous = settings.getSmsLowCredits();
            if (lowCredits == settings.lowCreditWarning()) return true;
            settings.setSmsLowCredits(lowCredits);
            try {
                store.save();
                return true;
            } catch (IllegalStateException e) {
                settings.setSmsLowCredits(previous);
                return false;
            }
        }
    }

    @PostMapping("/settings/sms/test")
    public String test(RedirectAttributes redirect) {
        return back(redirect, provider.testConnection().message());
    }

    @PostMapping("/settings/sms/quota")
    public String quota(RedirectAttributes redirect) {
        return back(redirect, provider.checkQuota().message());
    }

    @PostMapping("/settings/sms/disconnect")
    public synchronized String disconnect(RedirectAttributes redirect) {
        try {
            credentials.clear();
            provider.forgetQuota();
            return back(redirect, "The API key was removed and Automated SMS is off.");
        } catch (Exception e) {
            return back(redirect, "The saved API key could not be removed.");
        }
    }

    @PostMapping("/settings/sms/remove-old")
    public synchronized String removeRetired(RedirectAttributes redirect) {
        try {
            credentials.removeRetiredFiles();
            return back(redirect, "The old sign-in details were removed from this computer.");
        } catch (Exception e) {
            return back(redirect, "The old sign-in details could not be removed.");
        }
    }

    private static String back(RedirectAttributes redirect, String toast) {
        redirect.addFlashAttribute("toast", toast);
        return SETTINGS;
    }
}
