/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.util.logging;

import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.LogRecord;

/// Forwards `java.util.logging` records into the panel's own log file.
///
/// A few classes still log through JUL (the rescue module's
/// `OpenAiClient`, `ChatStore`). By default JUL prints to stderr, which in the
/// panel container only reaches docker logs — never `<data>/logs/*.log`, so
/// they look silent when diagnosing from the panel log. Installing this bridge
/// routes them through [Logger#LOG] like the rest of the panel.
public final class JulBridge {

    private JulBridge() {
    }

    /// Idempotent: installing twice keeps one handler.
    public static void install() {
        java.util.logging.Logger root = LogManager.getLogManager().getLogger("");
        for (Handler handler : root.getHandlers()) {
            if (handler instanceof BridgeHandler) {
                return;
            }
        }
        BridgeHandler bridge = new BridgeHandler();
        bridge.setLevel(Level.INFO);
        root.addHandler(bridge);
        // JUL's default ConsoleHandler would duplicate every line on stderr.
        for (Handler handler : root.getHandlers()) {
            if (handler != bridge && handler instanceof java.util.logging.ConsoleHandler) {
                root.removeHandler(handler);
            }
        }
    }

    private static final class BridgeHandler extends Handler {

        @Override
        public void publish(LogRecord record) {
            if (record == null || !isLoggable(record)) {
                return;
            }
            String message = record.getMessage();
            if (record.getParameters() != null && record.getParameters().length > 0 && message != null) {
                try {
                    message = java.text.MessageFormat.format(message, record.getParameters());
                } catch (RuntimeException ignored) {
                    // Keep the raw format string rather than losing the line.
                }
            }
            String logger = record.getLoggerName() == null ? "jul" : record.getLoggerName();
            String text = "[" + logger + "] " + (message == null ? "" : message);
            Throwable thrown = record.getThrown();
            int level = record.getLevel() == null ? Level.INFO.intValue() : record.getLevel().intValue();
            if (level >= Level.SEVERE.intValue()) {
                if (thrown != null) Logger.LOG.error(text, thrown);
                else Logger.LOG.error(text);
            } else if (level >= Level.WARNING.intValue()) {
                if (thrown != null) Logger.LOG.warning(text, thrown);
                else Logger.LOG.warning(text);
            } else {
                if (thrown != null) Logger.LOG.info(text, thrown);
                else Logger.LOG.info(text);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
