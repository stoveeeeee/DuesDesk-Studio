package com.fraternity.dues;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/** Update status for the bar on every page and for Settings, and the two things a person can do about it. */
@Controller
@ControllerAdvice
public class UpdateController {
    private final UpdateService updates;

    public UpdateController(UpdateService updates) {
        this.updates = updates;
    }

    @ModelAttribute
    public void addUpdate(Model model) {
        model.addAttribute("update", updates.getStatus());
        model.addAttribute("appVersion", updates.getCurrentVersion());
    }

    @GetMapping("/updates/status")
    @ResponseBody
    public UpdateService.Status status() {
        return updates.getStatus();
    }

    @PostMapping("/updates/check")
    @ResponseBody
    public UpdateService.Status check() {
        updates.checkInBackground();
        return updates.getStatus();
    }

    @PostMapping("/updates/install")
    @ResponseBody
    public Map<String, Boolean> install() {
        return Map.of("closing", updates.installNow());
    }
}
