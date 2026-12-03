package org.hdsl.studio.server;

import java.util.logging.Logger;

/** One logging sink for the whole process (JUL; Jetty's slf4j binds here too). */
public final class Log {

    private static final Logger LOGGER = Logger.getLogger("studio");

    private Log() {}

    public static void info(String msg) {
        LOGGER.info(msg);
    }

    public static void warn(String msg) {
        LOGGER.warning(msg);
    }

    public static void error(String msg, Throwable t) {
        LOGGER.log(java.util.logging.Level.SEVERE, msg, t);
    }
}
