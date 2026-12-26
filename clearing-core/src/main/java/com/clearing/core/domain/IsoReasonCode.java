package com.clearing.core.domain;

/**
 * Standardized ISO 20022 {@code ExternalStatusReason1Code} values used across
 * the clearing engine to classify payment rejections in {@code pacs.002.001.10}
 * status reports and audit records.
 *
 * <p>Each code maps to an official ISO 20022 external code set definition
 * enforced by SEPA and TARGET2 clearing infrastructures.</p>
 */
public enum IsoReasonCode {

    /**
     * Account number specified has been closed on the receiver's books.
     */
    AC04("Closed Account Number"),

    /**
     * Amount of funds available to cover specified message amount is insufficient.
     */
    AM04("Insufficient Funds"),

    /**
     * Regulatory Reason (e.g., positive match against OFAC, EU, or UN AML/Sanctions watchlists).
     */
    RR04("Regulatory Reason"),

    /**
     * File Format incomplete or invalid (e.g., XSD schema violation or malformed ISO 20022 payload).
     */
    FF01("Invalid File Format");

    private final String standardDescription;

    IsoReasonCode(String standardDescription) {
        this.standardDescription = standardDescription;
    }

    /**
     * Returns the official ISO 20022 human-readable description associated with this code.
     *
     * @return standardized ISO 20022 status reason description
     */
    public String standardDescription() {
        return standardDescription;
    }
}
