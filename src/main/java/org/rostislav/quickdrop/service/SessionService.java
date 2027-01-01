package org.rostislav.quickdrop.service;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import org.rostislav.quickdrop.model.EventType;
import org.rostislav.quickdrop.model.FileSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

/**
 * In-memory session management for admin and file-level access tokens.
 *
 * <p>Implements {@link HttpSessionListener} to remove tokens when their HTTP session expires.
 *
 * <p>Two separate token stores are maintained:
 * <ul>
 *   <li>{@code adminSessionTokens} — UUIDs issued after a successful admin password check.</li>
 *   <li>{@code fileSessions} — token → {@link FileSession} mappings that bind a token to
 *       the cleartext password and UUID of a password-protected file.</li>
 * </ul>
 */
@Service
public class SessionService implements HttpSessionListener {
    public static final String ADMIN_SESSION_TOKEN_ATTR = "admin-session-token";
    public static final String FILE_SESSION_TOKEN_ATTR = "file-session-token";

    private static final Logger logger = LoggerFactory.getLogger(SessionService.class);
    private final Set<String> adminSessionTokens = Collections.synchronizedSet(
            Collections.newSetFromMap(new java.util.LinkedHashMap<String, Boolean>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 1000; // Max 1000 concurrent admin sessions
                }
            })
    );
    private final Map<String, FileSession> fileSessions = Collections.synchronizedMap(
            new java.util.LinkedHashMap<String, FileSession>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, FileSession> eldest) {
                    return size() > 10000; // Max 10000 concurrent file sessions
                }
            }
    );

    /**
     * Lazily injected to avoid a startup-time circular dependency with the servlet listener
     * registration. {@code AnalyticsService} is only needed at runtime when a session expires.
     */
    @Autowired
    @Lazy
    private AnalyticsService analyticsService;

    /**
     * Lazily injected for the same reason as {@code analyticsService} above: only needed at
     * runtime when a session is created, not during servlet listener registration.
     */
    @Autowired
    @Lazy
    private ApplicationSettingsService applicationSettingsService;

    @Autowired
    private ConfigurableApplicationContext applicationContext;

    /**
     * Applies the currently configured session lifetime to every newly created session. Read
     * live rather than baked in at startup, so a settings change applies to the next session
     * created (already-open sessions keep their original interval). Stored setting is in
     * minutes; {@link HttpSession#setMaxInactiveInterval(int)} takes seconds.
     */
    @Override
    public void sessionCreated(HttpSessionEvent se) {
        long lifetimeMinutes = applicationSettingsService.getSessionLifetime();
        se.getSession().setMaxInactiveInterval((int) (lifetimeMinutes * 60));
    }

    /**
     * Removes admin and file session tokens when their HTTP session is invalidated or expires.
     *
     * <p>When the admin token is still present at destruction time the session expired due to
     * inactivity (the explicit logout path removes the attribute before calling
     * {@code session.invalidate()}). In that case an {@link EventType#ADMIN_SESSION_EXPIRE}
     * event is written to the activity log using the IP and user-agent stored at login time.
     */
    @Override
    public void sessionDestroyed(HttpSessionEvent se) {
        HttpSession session = se.getSession();
        Object adminToken = session.getAttribute(ADMIN_SESSION_TOKEN_ATTR);
        // A token revoked by a password change is already gone, so its session did not just expire.
        if (adminToken != null && adminSessionTokens.remove(adminToken.toString())) {
            String at = adminToken.toString();
            logger.info("Session destroyed, admin session token invalidated (id: {}...)", at.length() > 8 ? at.substring(0, 8) : "***");
            String ip = (String) session.getAttribute("admin-ip");
            String ua = (String) session.getAttribute("admin-ua");
            if (applicationContext.isActive()) {
                try {
                    analyticsService.logEvent(EventType.ADMIN_SESSION_EXPIRE, ip, ua);
                } catch (Exception e) {
                    logger.warn("Failed to log admin session expiry event", e);
                }
            }
        }

        Object fileSessionToken = session.getAttribute(FILE_SESSION_TOKEN_ATTR);
        if (fileSessionToken != null) {
            fileSessions.remove(fileSessionToken.toString());
            String ft = fileSessionToken.toString();
            logger.info("Session destroyed, file session token invalidated (id: {}...)", ft.length() > 8 ? ft.substring(0, 8) : "***");
        }
    }

    /** Returns the same token, so callers can chain into {@code session.setAttribute}. */
    public String addAdminToken(String token) {
        adminSessionTokens.add(token);
        logger.info("Admin session token added (id: {}...)", token.length() > 8 ? token.substring(0, 8) : "***");
        return token;
    }

    public String addFileSessionToken(String token, String password, String fileUuid) {
        fileSessions.put(token, new FileSession(password, fileUuid));
        logger.info("File session token added (id: {}...)", token.length() > 8 ? token.substring(0, 8) : "***");
        return token;
    }

    public boolean validateAdminToken(String string) {
        return adminSessionTokens.contains(string);
    }

    public boolean hasValidAdminSession(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) return false;
        Object token = session.getAttribute(ADMIN_SESSION_TOKEN_ATTR);
        return token != null && validateAdminToken(token.toString());
    }

    public void invalidateAdminSession(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return;
        }

        Object token = session.getAttribute(ADMIN_SESSION_TOKEN_ATTR);
        if (token != null) {
            adminSessionTokens.remove(token.toString());
            session.removeAttribute(ADMIN_SESSION_TOKEN_ATTR);
            String t = token.toString();
            logger.info("Admin session token invalidated (id: {}...)", t.length() > 8 ? t.substring(0, 8) : "***");
        }
    }

    /** Revokes every admin token except the one held by this request's session. */
    public void revokeOtherAdminTokens(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        Object current = session == null ? null : session.getAttribute(ADMIN_SESSION_TOKEN_ATTR);
        adminSessionTokens.removeIf(token -> !token.equals(current));
    }

    /**
     * Applies a changed upload password: the file session held by this request takes the new
     * password, and every other file session for the upload is dropped.
     */
    public void changeFileSessionPassword(HttpServletRequest request, String fileUuid, String password) {
        HttpSession session = request.getSession(false);
        Object current = session == null ? null : session.getAttribute(FILE_SESSION_TOKEN_ATTR);
        synchronized (fileSessions) {
            fileSessions.entrySet().removeIf(entry -> entry.getValue().getFileUuid().equals(fileUuid)
                    && !entry.getKey().equals(current));
            if (current != null) {
                fileSessions.computeIfPresent(current.toString(), (token, fileSession) ->
                        fileSession.getFileUuid().equals(fileUuid) ? new FileSession(password, fileUuid) : fileSession);
            }
        }
    }

    /** Call before storing a credential, so an id planted before login is never authenticated. */
    public static void rotateSessionId(HttpServletRequest request) {
        request.getSession();
        request.changeSessionId();
    }

    public boolean validateFileSessionToken(String sessionToken, String uuid) {
        FileSession fileSession = fileSessions.get(sessionToken);

        if (fileSession == null) {
            return false;
        }

        return fileSession.getFileUuid().equals(uuid);
    }

    /** @return the file session, or {@code null} if not found */
    public FileSession getPasswordForFileSessionToken(String sessionToken) {
        return fileSessions.get(sessionToken);
    }
}
