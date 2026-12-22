package com.fraternity.dues;

import java.util.List;

/** General categories for recording an organization's money in and out from the calendar. */
public final class TransactionCategories {
    /** The one inflow category tied to a roster member: it records a dues payment and updates their balance. */
    public static final String MEMBER_DUES = "Member dues";

    /** The outflow category that pays the IHQ bill. */
    public static final String HEADQUARTERS = "National / headquarters fees";
    /** The inflow category a rent payment shows up under in Cash Flow. */
    public static final String RENT = "Housing & rent income";

    public static final String OTHER_INCOME = "Other income";

    public static final List<String> INFLOW = List.of(
            MEMBER_DUES,
            "Initiation & new member fees",
            "Fundraising",
            "Donations & gifts",
            "Event & ticket sales",
            "Sponsorships",
            "Merchandise sales",
            RENT,
            "Grants & university funding",
            "Reimbursements received",
            "Interest & bank income",
            OTHER_INCOME);

    public static final List<String> OUTFLOW = List.of(
            HEADQUARTERS,
            "Insurance",
            "Events & socials",
            "Food & beverages",
            "Venue & rentals",
            "Philanthropy & charitable giving",
            "Recruitment",
            "Supplies & equipment",
            "Marketing & printing",
            "Travel & conferences",
            "House maintenance & repairs",
            "Utilities",
            "Software & subscriptions",
            "Bank & payment fees",
            "Awards & gifts",
            "Refunds issued",
            "Other expense");

    private TransactionCategories() {}
}
