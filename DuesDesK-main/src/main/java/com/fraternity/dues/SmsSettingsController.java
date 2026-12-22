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

/** The optional Automated Bulk SMS connection on the Settings page. */
@Controller
public class SmsSettingsController {
    private static final String SETTINGS = "redirect:/settings#messaging";

    /** {@code live} without {@code saved} means the connection comes from the server's environment. */
    public record Status(boolean saved, boolean enabled, boolean live, String fromNumber, String provider, String storeName, boolean oldTwilio) {}

    private final SmsCredentialStore credentials;
    private final SmsProvider provider;

    public SmsSettingsController(SmsCredentialStore credentials, SmsProvider provider) {
        this.credentials = credentials;
        this.provider = provider;
    }

    Status status() {
        SmsCredentialStore.Connection saved = credentials.connection();
        return new Status(saved != null, saved != null && saved.enabled(), provider.isConfigured(), saved == null ? "" : saved.fromNumber(),
                provider.name(), credentials.storeName(), credentials.hasOldTwilioFile());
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
    public synchronized String save(@RequestParam(defaultValue = "") String apiKey, @RequestParam(defaultValue = "") String fromNumber,
                                    @RequestParam(defaultValue = "false") boolean enabled, RedirectAttributes redirect) {
        String key = apiKey.trim();
        String from = TelnyxSmsProvider.e164(fromNumber);
        if (key.isEmpty() && credentials.connection() == null) return back(redirect, "Enter your Telnyx API key.");
        if (!key.isEmpty() && !key.matches("[\\x21-\\x7E]{10,256}")) return back(redirect, "That doesn't look like an API key. Copy it again from Telnyx.");
        if (from == null) return back(redirect, "Enter the sender number, for example +1 555 123 4567.");
        try {
            credentials.save(key.isEmpty() ? null : key.toCharArray(), from, enabled);
        } catch (Exception e) {
            LoggerFactory.getLogger(SmsSettingsController.class).error("Could not save the SMS connection", e);
            return back(redirect, "The API key could not be saved securely on this computer: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return back(redirect, enabled ? "Automated Bulk SMS is on. Click Test connection to check it."
                : "Connection saved. Automated Bulk SMS is off.");
    }

    @PostMapping("/settings/sms/test")
    public String test(RedirectAttributes redirect) {
        return back(redirect, provider.testConnection().message());
    }

    @PostMapping("/settings/sms/disconnect")
    public synchronized String disconnect(RedirectAttributes redirect) {
        try {
            credentials.clear();
            return back(redirect, "The API key was removed and Automated Bulk SMS is off.");
        } catch (Exception e) {
            return back(redirect, "The saved API key could not be removed.");
        }
    }

    @PostMapping("/settings/sms/remove-twilio")
    public synchronized String removeTwilio(RedirectAttributes redirect) {
        try {
            credentials.removeOldTwilioFile();
            return back(redirect, "The old Twilio details were removed from this computer.");
        } catch (Exception e) {
            return back(redirect, "The old Twilio details could not be removed.");
        }
    }

    private static String back(RedirectAttributes redirect, String toast) {
        redirect.addFlashAttribute("toast", toast);
        return SETTINGS;
    }
}
