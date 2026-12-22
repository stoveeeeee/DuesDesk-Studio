package com.fraternity.dues;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.Map;

/** Mobile Access on the Settings page. */
@Controller
public class MobileSyncController {
    private static final String SETTINGS = "redirect:/settings#mobileAccess";

    private final MobileSyncService sync;

    public MobileSyncController(MobileSyncService sync) {
        this.sync = sync;
    }

    /** Adds the status to the Settings page, which DashboardController renders. */
    @ControllerAdvice
    static class Page {
        private final MobileSyncService sync;

        Page(MobileSyncService sync) {
            this.sync = sync;
        }

        @ModelAttribute
        void addMobileStatus(Model model, HttpServletRequest request) {
            if ("/settings".equals(request.getRequestURI())) model.addAttribute("mobile", sync.status());
        }
    }

    @PostMapping("/settings/mobile/enable")
    public String enable(RedirectAttributes redirect) {
        try {
            sync.enable();
            redirect.addFlashAttribute("toast", "Mobile Access is on. Pair your phone next.");
        } catch (MobileSyncService.SyncException e) {
            redirect.addFlashAttribute("toast", e.getMessage());
        }
        return SETTINGS;
    }

    /** For the "Last synced" pill, which stays current while Settings is open. */
    @GetMapping("/settings/mobile/status")
    @ResponseBody
    public MobileSyncService.Status status() {
        return sync.status();
    }

    /** A code for one phone. */
    @PostMapping("/settings/mobile/pair")
    @ResponseBody
    public ResponseEntity<Object> pair() {
        try {
            return ResponseEntity.ok(sync.pair());
        } catch (MobileSyncService.SyncException e) {
            return ResponseEntity.status(502).body(Map.of("message", e.getMessage()));
        }
    }

    /** Asked while a code is showing, to see when a phone has used it. */
    @GetMapping("/settings/mobile/phones")
    @ResponseBody
    public ResponseEntity<Object> phones() {
        try {
            return ResponseEntity.ok(Map.of("phones", sync.phones()));
        } catch (MobileSyncService.SyncException e) {
            return ResponseEntity.status(502).body(Map.of("message", e.getMessage()));
        }
    }

    @PostMapping("/settings/mobile/sync")
    public String syncNow(RedirectAttributes redirect) {
        try {
            sync.syncNow();
            redirect.addFlashAttribute("toast", "Your phone is up to date.");
        } catch (MobileSyncService.SyncException e) {
            redirect.addFlashAttribute("toast", e.getMessage());
        }
        return SETTINGS;
    }

    @PostMapping("/settings/mobile/revoke")
    public String revoke(RedirectAttributes redirect) {
        try {
            int phones = sync.unlinkPhones();
            redirect.addFlashAttribute("toast", phones == 1 ? "1 phone is unlinked. It needs a new code to get back in." : phones + " phones are unlinked.");
        } catch (MobileSyncService.SyncException e) {
            redirect.addFlashAttribute("toast", e.getMessage() + " No phone was unlinked.");
        }
        return SETTINGS;
    }

    @PostMapping("/settings/mobile/off")
    public String turnOff(RedirectAttributes redirect) {
        redirect.addFlashAttribute("toast", sync.turnOff());
        return SETTINGS;
    }
}
