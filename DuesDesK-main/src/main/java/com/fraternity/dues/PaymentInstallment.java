package com.fraternity.dues;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.List;

public class PaymentInstallment {
    private String id;
    private String dueDate;
    private String description;
    private double amount;
    private double paidAmount;
    /** The {@link PaymentPlan} this belongs to; null on schedules saved before plans had their own record. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String planId;
    /** The payments and credits that went toward this installment, oldest first. Empty on ones paid before this was kept. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private List<Receipt> receipts = new ArrayList<>();
    /** When the member was last texted about this installment (ISO date-time), or null. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String lastRemindedAt;

    /** Money put toward an installment. {@code paymentKey} is the payment's key on the account, or null for a discount. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record Receipt(String date, double amount, String paymentKey) {}

    public PaymentInstallment() {}

    public PaymentInstallment(String id, String dueDate, String description, double amount) {
        this.id = id;
        this.dueDate = dueDate;
        this.description = description;
        this.amount = Money.cents(amount);
    }

    PaymentInstallment copy() {
        PaymentInstallment copy = new PaymentInstallment(id, dueDate, description, amount);
        copy.setPaidAmount(paidAmount);
        copy.planId = planId;
        copy.receipts = new ArrayList<>(receipts);
        copy.lastRemindedAt = lastRemindedAt;
        return copy;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getDueDate() { return dueDate; }
    public void setDueDate(String dueDate) { this.dueDate = dueDate; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public double getAmount() { return amount; }
    public void setAmount(double amount) { this.amount = Money.cents(amount); }
    public double getPaidAmount() { return paidAmount; }
    public void setPaidAmount(double paidAmount) { this.paidAmount = Money.cents(paidAmount); }
    /** Puts part of a payment (or a discount, with no key) toward this installment. */
    void receive(double amount, String date, String paymentKey) {
        setPaidAmount(paidAmount + amount);
        receipts.add(new Receipt(date, Money.cents(amount), paymentKey));
    }
    public List<Receipt> getReceipts() { return receipts; }
    public void setReceipts(List<Receipt> receipts) { this.receipts = receipts == null ? new ArrayList<>() : receipts; }
    public String getLastRemindedAt() { return lastRemindedAt; }
    public void setLastRemindedAt(String lastRemindedAt) { this.lastRemindedAt = lastRemindedAt; }
    public String getPlanId() { return planId; }
    public void setPlanId(String planId) { this.planId = planId; }
    @JsonIgnore
    public double getRemainingAmount() { return Money.cents(Math.max(0, amount - paidAmount)); }
    @JsonIgnore
    public boolean isPaid() { return getRemainingAmount() < 0.005; }
    @JsonIgnore
    public boolean isOverdue() {
        if (isPaid() || dueDate == null) return false;
        try {
            return java.time.LocalDate.parse(dueDate).isBefore(java.time.LocalDate.now());
        } catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }
}
