package com.fraternity.dues;

public class Resident {
    private String id;
    private String name;
    private String phoneNumber;
    private String room;
    private double monthlyRent;
    private double balanceDue;
    private double paidThisMonth;
    private String lastTextedDate = "Never";
    /** When this resident was last texted for real (ISO date-time), or null. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String lastRemindedAt;
    /** When they last texted back, as far as the treasurer noted it. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String lastReplyAt;
    private boolean muteReminders;
    // Itemized extras (utilities, parking, fines...). Each one is already included in balanceDue.
    private java.util.List<ChargeRecord> charges = new java.util.ArrayList<>();
    /**
     * The roster member this resident is, for social clearance. null = not decided yet (DuesDesk links by matching
     * name); "" = explicitly not a member; otherwise a member id.
     */
    private String linkedMemberId;
    /** Optional, for "Open in Email" reminders. */
    private String email = "";

    /** Rent paid beyond what is due. New charges use it up first. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
    private double creditBalance;
    /** Every rent payment recorded since 1.2, oldest first. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private java.util.List<RentPayment> payments = new java.util.ArrayList<>();
    /** Rent marked as paid with no payment behind it, and its month. See {@link Member#getPaidUnlisted()}. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
    private double paidUnlisted;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String paidUnlistedMonth;

    /** {@code inCash} is false when the same deposit reaches Cash Flow another way, such as a bank import. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record RentPayment(String id, String date, double amount, boolean inCash) {}

    public Resident() {}

    public Resident(String id, String name, String phoneNumber, String room,
                    double monthlyRent, double balanceDue, double paidThisMonth) {
        this.id = id;
        this.name = name;
        this.phoneNumber = phoneNumber;
        this.room = room;
        this.monthlyRent = Money.cents(monthlyRent);
        this.balanceDue = Money.cents(balanceDue);
        this.paidThisMonth = Money.cents(paidThisMonth);
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public String getStatus() { return Money.positive(balanceDue) ? "Balance Due" : "Paid Up"; }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getLinkedMemberId() { return linkedMemberId; }
    public void setLinkedMemberId(String linkedMemberId) { this.linkedMemberId = linkedMemberId; }
    public String getEmail() { return email == null ? "" : email; }
    public void setEmail(String email) { this.email = email; }
    /** True once someone decided: linked to a member, or marked as not a member. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isLinkDecided() { return linkedMemberId != null; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getPhoneNumber() { return phoneNumber; }
    public void setPhoneNumber(String phoneNumber) { this.phoneNumber = phoneNumber; }
    public String getRoom() { return room; }
    public void setRoom(String room) { this.room = room; }
    public double getMonthlyRent() { return monthlyRent; }
    public void setMonthlyRent(double monthlyRent) { this.monthlyRent = Money.cents(monthlyRent); }
    public double getBalanceDue() { return balanceDue; }
    public void setBalanceDue(double balanceDue) { this.balanceDue = Money.cents(balanceDue); }
    public double getCreditBalance() { return creditBalance; }
    public void setCreditBalance(double creditBalance) { this.creditBalance = Money.cents(creditBalance); }
    public java.util.List<RentPayment> getPayments() { return payments; }
    public void setPayments(java.util.List<RentPayment> payments) { this.payments = payments == null ? new java.util.ArrayList<>() : payments; }
    public double getPaidUnlisted() { return paidUnlisted; }
    public void setPaidUnlisted(double paidUnlisted) { this.paidUnlisted = Money.cents(paidUnlisted); }
    public String getPaidUnlistedMonth() { return paidUnlistedMonth; }
    public void setPaidUnlistedMonth(String paidUnlistedMonth) { this.paidUnlistedMonth = paidUnlistedMonth; }

    /** Moves the rent balance by {@code amount}: a charge is above 0, a payment below. Past 0 it becomes credit. */
    void addToBalance(double amount) {
        double net = Money.cents(balanceDue - creditBalance + amount);
        setBalanceDue(Math.max(0, net));
        setCreditBalance(Math.max(0, -net));
    }

    public double getPaidThisMonth() { return paidThisMonth; }
    public void setPaidThisMonth(double paidThisMonth) { this.paidThisMonth = Money.cents(paidThisMonth); }
    public String getLastReplyAt() { return lastReplyAt; }
    public void setLastReplyAt(String lastReplyAt) { this.lastReplyAt = lastReplyAt; }
    public String getLastRemindedAt() { return lastRemindedAt; }
    public void setLastRemindedAt(String lastRemindedAt) { this.lastRemindedAt = lastRemindedAt; }
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String getTextedLabel() { return TextQueueService.textedLabel(lastRemindedAt, lastReplyAt, lastTextedDate); }
    public String getLastTextedDate() { return lastTextedDate; }
    public void setLastTextedDate(String lastTextedDate) { this.lastTextedDate = lastTextedDate; }
    public boolean isMuteReminders() { return muteReminders; }
    public void setMuteReminders(boolean muteReminders) { this.muteReminders = muteReminders; }
    public java.util.List<ChargeRecord> getCharges() {
        if (charges == null) charges = new java.util.ArrayList<>();
        return charges;
    }
    public void setCharges(java.util.List<ChargeRecord> charges) { this.charges = charges; }
}
