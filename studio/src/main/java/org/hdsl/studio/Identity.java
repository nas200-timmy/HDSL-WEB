package org.hdsl.studio;

/**
 * An authenticated caller. MANAGED mode has exactly one identity (the panel);
 * STANDALONE mode has one per local account.
 */
public record Identity(String id, String name) {

    public static final Identity PANEL = new Identity("panel", "panel");
}
