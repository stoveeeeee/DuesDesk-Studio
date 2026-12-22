package com.fraternity.dues;

import com.fraternity.dues.FinancialSnapshotService.Purchase;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PurchaseReaderTest {
    private static final Purchase SHIRTS = new Purchase(850, "shirts", "routine", null);
    private final List<ChairBudget> budgets = List.of(new ChairBudget("s", "Social", 1000), new ChairBudget("h", "House Manager", 1000));

    private void reads(String message, double amount, String item, String urgency, String budget) {
        assertEquals(new Purchase(amount, item, urgency, budget), PurchaseReader.read(message, null, budgets), message);
    }

    @Test
    void aPurchaseIsReadFromPlainWords() {
        reads("Can we spend $850 on rush shirts?", 850, "rush shirts", "routine", null);
        reads("can we drop 1.2k on a DJ for formal this weekend", 1200, "a DJ for formal", "soon", null);
        reads("Should we buy new couches for $1,200.50? We need them soon.", 1200.50, "new couches", "soon", null);
        reads("could we get 40 hoodies for 900 bucks", 900, "40 hoodies", "routine", null);
        reads("Is a $2,500 bus for the retreat ok", 2500, "bus for the retreat", "routine", null);
        reads("Can we spend $300 on pizza out of the Social budget?", 300, "pizza", "routine", "s");
        reads("emergency: $4000 to fix the furnace, house manager's budget", 4000, "the furnace", "emergency", "h");
        reads("can we spend 20 on pizza", 20, "pizza", "routine", null);
        reads("can we afford $600?", 600, "this", "routine", null);
        reads("40 shirts at $12 each?", 480, "40 shirts", "routine", null);
        reads("can we get 25 formal tickets for $30.50 a person", 762.50, "25 formal tickets", "routine", null);
        reads("what about $900 for a photo booth", 900, "a photo booth", "routine", null);
    }

    @Test
    void aFollowUpIsNotANewPurchase() {
        for (String message : List.of("what about $600?", "can we afford $600 instead?", "What if 3 guys pay $200 each?", "what if we collect $900 for dues",
                "How does it look if we wait 2 weeks?", "can we do $600 for it", "he owes $300 for shirts", "$500 on Friday?")) assertNull(PurchaseReader.read(message, SHIRTS, budgets), message);
        assertNull(PurchaseReader.read("how much is overdue", null, budgets));
        assertNull(PurchaseReader.read("can we get shirts at $12 each", null, budgets));
        assertTrue(PurchaseReader.needsTotal("can we get shirts at $12 each"));
        assertFalse(PurchaseReader.needsTotal("can we get 40 shirts at $12 each"));
        assertTrue(PurchaseReader.needsPrice("Can we get new couches?"));
        assertFalse(PurchaseReader.needsPrice("Can we get new couches for $900?"));
        assertFalse(PurchaseReader.needsPrice("what if we wait"));
    }
}
