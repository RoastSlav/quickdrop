package org.rostislav.quickdrop.service;

/** The paste was edited after the caller loaded the version it is trying to save over. */
public class StalePasteException extends RuntimeException {
    public StalePasteException(String uuid) {
        super("Paste " + uuid + " was changed since it was loaded");
    }
}
