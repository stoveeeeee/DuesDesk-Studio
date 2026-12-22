package com.fraternity.dues;

import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Map;
import java.util.function.Supplier;

/** The text queue drawer's requests (templates/text-queue.html). */
@RestController
public class TextQueueController {

    private final TextQueueService service;
    private final Store store;

    public TextQueueController(TextQueueService service, Store store) {
        this.service = service;
        this.store = store;
    }

    /** Builds a queue. Changes nothing; it is a POST only because a selection can be longer than an address allows. */
    @PostMapping("/text-queue")
    public TextQueueService.Queue queue(@RequestBody TextQueueService.Request request) {
        return service.queue(request, LocalDate.now());
    }

    @PostMapping("/text-queue/log")
    public ResponseEntity<Map<String, Object>> log(@RequestBody TextQueueService.Sent sent) {
        return respond(() -> service.log(sent));
    }

    @PostMapping("/text-queue/send")
    public ResponseEntity<TextQueueService.AutoSent> send(@RequestBody TextQueueService.Sent sent) {
        TextQueueService.AutoSent result;
        try {
            result = service.autoSend(sent);
        } catch (IllegalStateException e) {
            LoggerFactory.getLogger(TextQueueController.class).error("Unable to record an automatic text", e);
            result = TextQueueService.AutoSent.refused("The text may have gone out, but that could not be saved. Check the application log.");
        }
        return ResponseEntity.status(result.ok() ? 200 : 400).body(result);
    }

    /** What was texted to one person and whether they answered. */
    @org.springframework.web.bind.annotation.GetMapping("/text-queue/texts")
    public TextQueueService.Conversation texts(@RequestParam String id) {
        return service.conversation(id);
    }

    public record Reply(String id, String body) {}

    @PostMapping("/text-queue/reply")
    public ResponseEntity<Object> reply(@RequestBody Reply reply) {
        return conversation(() -> service.reply(reply.id(), reply.body()));
    }

    @PostMapping("/text-queue/texts/{textId}/remove")
    public ResponseEntity<Object> remove(@org.springframework.web.bind.annotation.PathVariable String textId, @RequestParam String id) {
        return conversation(() -> service.removeText(id, textId));
    }

    private static ResponseEntity<Object> conversation(Supplier<TextQueueService.Conversation> change) {
        try {
            TextQueueService.Conversation result = change.get();
            return ResponseEntity.status(result.ok() ? 200 : 400).body(result);
        } catch (IllegalStateException e) {
            LoggerFactory.getLogger(TextQueueController.class).error("Unable to save the text history", e);
            return ResponseEntity.status(500).body(Map.of("ok", false, "message", "That could not be saved. Check the application log."));
        }
    }

    @PostMapping("/text-queue/template")
    public ResponseEntity<Map<String, Object>> saveTemplate(@RequestParam String template) {
        if (template.length() > TextQueueService.MAX_MESSAGE) {
            return respond(() -> Store.ChangeResult.refused("Keep the message under 1,600 characters."));
        }
        return respond(() -> {
            synchronized (store) {
                AppSettings settings = store.getSettings();
                String previous = settings.getTextQueueTemplate();
                settings.setTextQueueTemplate(template.equals(TextQueueService.DEFAULT_TEMPLATE) ? "" : template.strip());
                try {
                    store.save();
                } catch (IllegalStateException e) {
                    settings.setTextQueueTemplate(previous);
                    throw e;
                }
            }
            return new Store.ChangeResult(true, "Template saved. New queues start from it.");
        });
    }

    private static ResponseEntity<Map<String, Object>> respond(Supplier<Store.ChangeResult> change) {
        try {
            Store.ChangeResult result = change.get();
            return ResponseEntity.status(result.ok() ? 200 : 400).body(Map.of("ok", result.ok(), "message", result.message()));
        } catch (IllegalStateException e) {
            LoggerFactory.getLogger(TextQueueController.class).error("Unable to save the text queue change", e);
            return ResponseEntity.status(500).body(Map.of("ok", false, "message", "That could not be saved. Check the application log."));
        }
    }
}
