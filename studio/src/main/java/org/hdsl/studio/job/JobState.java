package org.hdsl.studio.job;

/**
 * Job lifecycle (docs/studio.md §7). AWAITING_APPROVAL is produced only by the
 * agent/automation path; a human's quick-generate goes straight to QUEUED.
 */
public enum JobState {
    AWAITING_APPROVAL,
    QUEUED,
    RUNNING,
    DONE,
    FAILED,
    BLOCKED,    // moderation rejected; never retry, needs a human
    CANCELLED,
    REJECTED,   // approval denied
    UNKNOWN;    // process restarted mid-flight; reconcile with the provider

    public boolean terminal() {
        return this == DONE || this == FAILED || this == BLOCKED
                || this == CANCELLED || this == REJECTED;
    }
}
