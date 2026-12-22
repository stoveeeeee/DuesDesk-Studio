package com.fraternity.dues;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * How a member's installments repeat and whether the plan is on hold. The amounts and dates themselves live in
 * {@link Member#getInstallments()}. Optional: schedules saved before this existed have none, and {@link PaymentPlans}
 * works out their cadence from the dates.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PaymentPlan {
    private String id;
    /** One of {@link PaymentPlans#CADENCES}, or null to read it from the installment dates. */
    private String cadence;
    /** Days between installments, for the custom cadence. */
    private int intervalDays;
    private String startDate;
    /** ISO date the plan was put on hold, or null while it is running. */
    private String pausedOn;
    /** ISO date the plan was canceled, or null. */
    private String endedOn;

    public PaymentPlan() {}

    public PaymentPlan(String id, String cadence, int intervalDays, String startDate) {
        this.id = id;
        this.cadence = cadence;
        this.intervalDays = intervalDays;
        this.startDate = startDate;
    }

    PaymentPlan copy() {
        PaymentPlan copy = new PaymentPlan(id, cadence, intervalDays, startDate);
        copy.pausedOn = pausedOn;
        copy.endedOn = endedOn;
        return copy;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getCadence() { return cadence; }
    public void setCadence(String cadence) { this.cadence = cadence; }
    public int getIntervalDays() { return intervalDays; }
    public void setIntervalDays(int intervalDays) { this.intervalDays = intervalDays; }
    public String getStartDate() { return startDate; }
    public void setStartDate(String startDate) { this.startDate = startDate; }
    public String getPausedOn() { return pausedOn; }
    public void setPausedOn(String pausedOn) { this.pausedOn = pausedOn; }
    public String getEndedOn() { return endedOn; }
    public void setEndedOn(String endedOn) { this.endedOn = endedOn; }
}
