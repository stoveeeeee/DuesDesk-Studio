package com.fraternity.dues;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;

/** Uploading a GreekBill roster, reviewing what it would change, and applying what was ticked. */
@Controller
public class GreekBillImportController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GreekBillImportController.class);
    private static final long MAX_BYTES = 5L * 1024 * 1024;

    /** One table of the review page. */
    public record Group(String state, String title, String help, List<GreekBillImportService.Item> items) {}

    /** Amounts on the review page: "$1,200.00", or "$50.00 credit" when the chapter owes them. */
    public static final class Format {
        public String money(double value) {
            return String.format(Locale.US, "$%,.2f", Math.abs(value)) + (value <= -Money.HALF_CENT ? " credit" : "");
        }
    }

    private final GreekBillImportService imports;
    private final ObjectMapper json = new ObjectMapper();

    public GreekBillImportController(GreekBillImportService imports) { this.imports = imports; }

    @PostMapping("/upload-csv")
    public String upload(@RequestParam("file") MultipartFile file, RedirectAttributes redirect) {
        try {
            if (file.isEmpty()) throw new IllegalArgumentException("Choose GreekBill's PDF or CSV export first.");
            if (file.getSize() > MAX_BYTES) throw new IllegalArgumentException("GreekBill files can be up to 5 MB. Nothing was changed.");
            return "redirect:/upload-csv/" + imports.open(file.getOriginalFilename(), file.getBytes());
        } catch (IllegalArgumentException e) {
            return refused(redirect, e.getMessage());
        } catch (Exception e) {
            log.error("GreekBill file could not be read", e);
            return refused(redirect, "That file couldn't be read. Nothing was changed.");
        }
    }

    @GetMapping("/upload-csv/{token}")
    public String review(@PathVariable String token, Model model, RedirectAttributes redirect) {
        GreekBillImportService.Review review = imports.review(token);
        if (review == null) return refused(redirect, "That review is no longer open. Nothing was changed. Upload the file again.");
        model.addAttribute("review", review);
        model.addAttribute("today", LocalDate.now());
        model.addAttribute("format", new Format());
        model.addAttribute("groups", List.of(
                new Group("ASK", "Needs your answer", "DuesDesk won't guess who these are. Unanswered ones are left out.", review.in("ASK")),
                new Group("CHANGE", "Different from DuesDesk", "Ticked accounts take GreekBill's balance. Payments, charges, plans and notes already saved all stay.", review.in("CHANGE")),
                new Group("NEW", "Not on your roster yet", "Ticked accounts are added.", review.in("NEW"))));
        return "import-review";
    }

    @PostMapping("/upload-csv/{token}/discard")
    public String discard(@PathVariable String token, RedirectAttributes redirect) {
        imports.discard(token);
        redirect.addFlashAttribute("toast", "Import cancelled. Nothing was changed.");
        return "redirect:/upload-docs";
    }

    /** {@code decisions} is one JSON field, because a big roster would pass the server's limit on form fields. */
    @PostMapping("/upload-csv/{token}/apply")
    public String apply(@PathVariable String token, @RequestParam String decisions, @RequestParam(defaultValue = "") String date, RedirectAttributes redirect) {
        try {
            LocalDate day = date.isBlank() ? LocalDate.now() : LocalDate.parse(date);
            if (day.isAfter(LocalDate.now())) throw new IllegalArgumentException("Payments can't be dated in the future. Nothing was changed.");
            Store.GreekBillResult result = imports.apply(token, json.readValue(decisions, new TypeReference<List<GreekBillImportService.Decision>>() {}), day);
            StringBuilder toast = new StringBuilder("GreekBill import finished: ").append(result.updated()).append(" updated, ").append(result.added()).append(" added");
            if (result.payments() > 0) toast.append(String.format(Locale.US, ", $%,.2f recorded as paid", result.payments()));
            if (result.charged() > 0) toast.append(String.format(Locale.US, ", $%,.2f added to balances", result.charged()));
            redirect.addFlashAttribute("toast", toast.append(". You can undo it under Last import.").toString());
            return "redirect:/upload-docs";
        } catch (IllegalArgumentException | DateTimeParseException | com.fasterxml.jackson.core.JsonProcessingException e) {
            boolean ours = e.getClass() == IllegalArgumentException.class;
            redirect.addFlashAttribute("toast", ours ? e.getMessage() : "Those choices couldn't be read. Nothing was changed.");
            redirect.addFlashAttribute("toastTone", "warning");
            return "redirect:/upload-csv/" + token;
        } catch (Exception e) {
            log.error("GreekBill import could not be saved", e);
            redirect.addFlashAttribute("toast", "The import couldn't be saved. Nothing was changed.");
            redirect.addFlashAttribute("toastTone", "warning");
            return "redirect:/upload-csv/" + token;
        }
    }

    private static String refused(RedirectAttributes redirect, String message) {
        redirect.addFlashAttribute("toast", message);
        redirect.addFlashAttribute("toastTone", "warning");
        return "redirect:/upload-docs";
    }
}
