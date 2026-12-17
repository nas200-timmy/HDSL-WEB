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
}
