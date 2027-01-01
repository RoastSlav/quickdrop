package org.rostislav.quickdrop.service;

/**
 * Thrown by {@link ApplicationSettingsService} when an uploaded logo is not accepted.
 */
public class InvalidLogoException extends RuntimeException {
    public InvalidLogoException(String message) {
        super(message);
    }
}
