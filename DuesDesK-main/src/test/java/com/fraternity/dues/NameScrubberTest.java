package com.fraternity.dues;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NameScrubberTest {
    private final NameScrubber scrubber = new NameScrubber(List.of("Jake Morrison", "Will Page", "José Núñez", "Bill Rush", "Alex J. O'Brien", "Bo Smith-Jones"),
            "Gamma Omega Chapter");

    @Test
    void namesAreTakenOutHoweverTheyAreWritten() {
        assertEquals("What if a member pays first?", scrubber.text("What if Jake pays first?"));
        assertEquals("a member's jersey", scrubber.text("jake morrison's jersey"));
        assertEquals("a member still owes", scrubber.text("MORRISON, JAKE still owes"));
        assertEquals("shirts from a member", scrubber.text("shirts from jose nunez"));
        assertEquals("shirts from a member", scrubber.text("shirts from José"));
        assertEquals("a member and a member", scrubber.text("Alex J. O'Brien and Bo Smith-Jones"));
        assertEquals("does a member owe more", scrubber.text("does will page owe more"));
        assertEquals("a member owes us", scrubber.text("Will owes us"));
        assertEquals("ask a member", scrubber.text("ask Bill"));
    }

    @Test
    void ordinaryWordsThatAreAlsoNamesStay() {
        for (String text : List.of("Will we have enough for the IHQ bill?", "The IHQ Bill is due", "rush shirts", "Can we pay the bill? Will it fit?",
                "WILL THE BILL FIT?", "Rush week food, page 2", "so do we wait", "Rush shirts")) assertEquals(text, scrubber.text(text));
        assertEquals("Rush", scrubber.label("Rush"));
        assertEquals("House Manager", scrubber.label("House Manager"));
        assertEquals("Social (a member)", scrubber.label("Social (Jake)"));
    }

    @Test
    void contactDetailsAreTakenOutAndAmountsStay() {
        assertEquals("call [removed] or [removed]", scrubber.text("call (555) 234-0001 or 555-234-0001"));
        assertEquals("[removed] and [removed]", scrubber.text("jake.m@example.com and @jakem-22"));
        assertEquals("[removed] ID [removed]", scrubber.text("https://venmo.com/u/jakem ID 1234567"));
        assertEquals("$1,250.50 or $12000 or 850", scrubber.text("$1,250.50 or $12000 or 850"));
        assertEquals("our chapter shirts", scrubber.text("gamma omega chapter shirts"));
        assertEquals("", scrubber.text(null));
    }
}
