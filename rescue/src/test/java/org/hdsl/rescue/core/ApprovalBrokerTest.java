/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The broker keeps the pending approval payload so a surface that connects
/// late (or reloads) can replay the card instead of hanging the turn.
class ApprovalBrokerTest {

    @Test
    void pendingPayloadIsVisibleUntilResolved() {
        ApprovalBroker broker = new ApprovalBroker();
        Approval approval = new Approval("ap-1", new ToolCall("c1", "run_command", "{}"), "run_command ls", "exec", null);

        var future = broker.await("ap-1", approval);
        assertTrue(broker.hasPending());
        assertNotNull(broker.pendingApproval());
        assertEquals("ap-1", broker.pendingApproval().approvalId());

        assertTrue(broker.resolve("ap-1", ApprovalBroker.Answer.once()));
        assertFalse(broker.hasPending());
        assertNull(broker.pendingApproval());
        assertEquals(Approval.Choice.ONCE, future.join().choice());
    }

    @Test
    void cancelBeforeAwaitDoesNotHang() {
        ApprovalBroker broker = new ApprovalBroker();
        broker.cancelAll();
        var future = broker.await("ap-late", new Approval("ap-late", new ToolCall("c1", "write_file", "{}"), "w", "edit", null));
        assertEquals(Approval.Choice.REJECT_WITH_REASON, future.join().choice());
        assertNull(broker.pendingApproval());
    }

    @Test
    void rearmClearsTheCancellationLatchForTheNextTurn() {
        ApprovalBroker broker = new ApprovalBroker();
        broker.cancelAll();
        broker.rearm();
        var future = broker.await("ap-next", new Approval("ap-next", new ToolCall("c2", "run_command", "{}"), "ls", "exec", null));
        assertTrue(broker.hasPending());
        assertTrue(broker.resolve("ap-next", ApprovalBroker.Answer.once()));
        assertEquals(Approval.Choice.ONCE, future.join().choice());
    }

    /// Parallel sub-agents can raise several approvals at once: all stay
    /// pending (in arrival order), resolving one leaves the others waiting,
    /// and cancelAll rejects every one of them.
    @Test
    void severalParallelApprovalsAreQueuedInArrivalOrder() {
        ApprovalBroker broker = new ApprovalBroker();
        var a = broker.await("ap-a", new Approval("ap-a", new ToolCall("c1", "Write", "{}"), "a", "edit", null));
        var b = broker.await("ap-b", new Approval("ap-b", new ToolCall("c2", "Bash", "{}"), "b", "exec", null));
        assertTrue(broker.hasPending());
        assertEquals(2, broker.pendingApprovals().size());
        assertEquals("ap-a", broker.pendingApprovals().get(0).approvalId());
        assertEquals("ap-a", broker.pendingApproval().approvalId());

        assertTrue(broker.resolve("ap-a", ApprovalBroker.Answer.once()));
        assertEquals(Approval.Choice.ONCE, a.join().choice());
        assertFalse(b.isDone(), "the other approval is still waiting");
        assertEquals(1, broker.pendingApprovals().size());
        assertEquals("ap-b", broker.pendingApproval().approvalId());

        broker.cancelAll();
        assertEquals(Approval.Choice.REJECT_WITH_REASON, b.join().choice());
        assertFalse(broker.hasPending());
    }

    /// rearm must release (not silently drop) futures left over from a
    /// previous turn so a worker blocked on one never hangs forever.
    @Test
    void rearmCompletesLeftoverFutures() {
        ApprovalBroker broker = new ApprovalBroker();
        var leftover = broker.await("ap-old", new Approval("ap-old", new ToolCall("c1", "Write", "{}"), "w", "edit", null));
        broker.rearm();
        assertTrue(leftover.isDone(), "rearm must complete leftover futures");
        assertEquals(Approval.Choice.REJECT_WITH_REASON, leftover.join().choice());
        assertFalse(broker.hasPending());
        assertNull(broker.pendingApproval());
    }
}
