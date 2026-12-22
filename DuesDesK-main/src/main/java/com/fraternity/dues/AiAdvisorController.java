package com.fraternity.dues;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Supplier;

/** The financial advisor on the Financial Overview page, and its connection on the Settings page. */
@Controller
public class AiAdvisorController {
    private static final String CONVERSATION = "advisorConversation";
    private static final String SETTINGS = "redirect:/settings#advisor";

    private final AiAdvisorService advisor;
    private final AiCredentialStore credentials;

    public AiAdvisorController(AiAdvisorService advisor, AiCredentialStore credentials) {
        this.advisor = advisor;
        this.credentials = credentials;
    }

    /** {@code service} is "gemini", "groq" or "other", for the list in Settings. */
    public record Status(AiAdvisorService.Settings connection, String service, String host, boolean hasKey, String storeName) {}

    Status status() {
        AiAdvisorService.Settings settings = advisor.settings();
        AiCredentialStore.Connection saved = credentials.connection();
        String service = settings.endpoint().equals(AiAdvisorService.GEMINI) ? "gemini" : settings.endpoint().equals(AiAdvisorService.GROQ) ? "groq" : "other";
        return new Status(settings, service, URI.create(settings.endpoint()).getHost(), saved != null && saved.hasKey(), credentials.storeName());
    }

    /** Adds {@link #status()} to the two pages that show it, which DashboardController renders. */
    @ControllerAdvice
    static class Pages {
        private final AiAdvisorController controller;

        Pages(AiAdvisorController controller) {
            this.controller = controller;
        }

        @ModelAttribute
        void addAdvisorStatus(Model model, HttpServletRequest request) {
            if ("/settings".equals(request.getRequestURI()) || "/numbers".equals(request.getRequestURI())) model.addAttribute("advisor", controller.status());
        }
    }

    // ------------------------------------------------------------------ the conversation

    public record Check(String amount, String purpose, String urgency, String budgetId) {}

    public record Question(String message) {}

    @PostMapping("/advisor/check")
    @ResponseBody
    public ResponseEntity<AiAdvisorService.Answer> check(@RequestBody Check check, HttpSession session) {
        double amount;
        try {
            amount = Double.parseDouble(NumberInputWebConfig.normalize(check.amount() == null ? "" : check.amount().replaceFirst("^\\s*\\$", "")));
        } catch (NumberFormatException e) {
            return ResponseEntity.badRequest().body(AiAdvisorService.Answer.refused(
                    "Enter a valid amount; use commas only as thousands separators (for example, 1,000.00)."));
        }
        FinancialSnapshotService.Purchase purchase = new FinancialSnapshotService.Purchase(amount, check.purpose(),
                check.urgency() == null ? "routine" : check.urgency(), check.budgetId());
        return respond(() -> advisor.check(conversation(session), purchase, LocalDate.now()));
    }

    @PostMapping("/advisor/ask")
    @ResponseBody
    public ResponseEntity<AiAdvisorService.Answer> ask(@RequestBody Question question, HttpSession session) {
        return respond(() -> advisor.ask(conversation(session), question.message(), LocalDate.now()));
    }

    /** The conversation so far, for coming back to the page. */
    @GetMapping("/advisor/conversation")
    @ResponseBody
    public List<AiAdvisorService.Answer> conversationSoFar(HttpSession session) {
        return advisor.history(conversation(session));
    }

    @PostMapping("/advisor/clear")
    @ResponseBody
    public void clear(HttpSession session) {
        advisor.clear(conversation(session));
    }

    private static AiAdvisorService.Conversation conversation(HttpSession session) {
        synchronized (session) {
            if (session.getAttribute(CONVERSATION) instanceof AiAdvisorService.Conversation current) return current;
            AiAdvisorService.Conversation started = new AiAdvisorService.Conversation();
            session.setAttribute(CONVERSATION, started);
            return started;
        }
    }

    private static ResponseEntity<AiAdvisorService.Answer> respond(Supplier<AiAdvisorService.Answer> work) {
        try {
            AiAdvisorService.Answer answer = work.get();
            return ResponseEntity.status(answer.ok() ? 200 : 400).body(answer);
        } catch (IllegalStateException e) {
            // A bill typed wrongly in Settings, or books that can't be saved. The message says which.
            LoggerFactory.getLogger(AiAdvisorController.class).error("The advisor could not read the chapter's figures", e);
            return ResponseEntity.status(500).body(AiAdvisorService.Answer.refused(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ the connection

    @PostMapping("/settings/advisor")
    public synchronized String save(@RequestParam(defaultValue = "gemini") String service, @RequestParam(defaultValue = "") String endpoint,
                                    @RequestParam(defaultValue = "") String model, @RequestParam(defaultValue = "") String apiKey, RedirectAttributes redirect) {
        boolean other = !service.equals("gemini") && !service.equals("groq");
        String address = service.equals("gemini") ? AiAdvisorService.GEMINI : service.equals("groq") ? AiAdvisorService.GROQ : endpoint.strip().replaceAll("/+$", "");
        String name = !model.isBlank() ? model.strip() : service.equals("groq") ? AiAdvisorService.GROQ_MODEL : service.equals("gemini") ? AiAdvisorService.GEMINI_MODEL : "";
        String key = apiKey.strip();
        if (!AiAdvisorService.validEndpoint(address)) return back(redirect, "Enter the service's address. It has to start with https://.");
        if (!name.matches("[\\w./:@-]{1,120}")) return back(redirect, "Enter the model's name, for example " + AiAdvisorService.GEMINI_MODEL + ".");
        if (!key.isEmpty() && !key.matches("[\\x21-\\x7E]{8,512}")) return back(redirect, "That doesn't look like an API key. Copy it again.");
        AiCredentialStore.Connection saved = credentials.connection();
        boolean kept = saved != null && saved.hasKey();
        // A saved key must never go to a different service than the one it was entered for.
        boolean moved = kept && !origin(saved.endpoint()).equals(origin(address));
        if (key.isEmpty() && (moved || !kept && !other)) return back(redirect, moved ? "Enter the key for the new service. The saved one belongs to the old one." : "Enter your API key.");
        try {
            credentials.save(key.isEmpty() ? null : key.toCharArray(), address, name);
        } catch (Exception e) {
            LoggerFactory.getLogger(AiAdvisorController.class).error("Could not save the AI connection", e);
            return back(redirect, "The API key could not be saved securely on this computer: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return back(redirect, "Saved. Click Test Connection to check it.");
    }

    private static String origin(String address) {
        URI uri = URI.create(address);
        return uri.getScheme() + "://" + uri.getAuthority();
    }

    @PostMapping("/settings/advisor/test")
    public String test(RedirectAttributes redirect) {
        return back(redirect, advisor.test());
    }

    @PostMapping("/settings/advisor/disconnect")
    public synchronized String disconnect(RedirectAttributes redirect) {
        try {
            credentials.clear();
            return back(redirect, "The AI connection was removed. The advisor answers by itself again.");
        } catch (Exception e) {
            return back(redirect, "The saved AI connection could not be removed.");
        }
    }

    private static String back(RedirectAttributes redirect, String toast) {
        redirect.addFlashAttribute("toast", toast);
        return SETTINGS;
    }
}
