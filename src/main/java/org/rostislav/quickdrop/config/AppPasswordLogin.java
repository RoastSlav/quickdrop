package org.rostislav.quickdrop.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

import java.io.Serializable;
import java.security.Principal;
import java.util.List;

/** Principal of an app-password login, tied to the password hash it was verified against. */
public record AppPasswordLogin(String passwordHash) implements Principal, Serializable {

    /** Moves the caller's app login, if it has one, onto a new password hash. */
    public static void renew(String passwordHash, HttpServletRequest request, HttpServletResponse response) {
        Authentication current = SecurityContextHolder.getContext().getAuthentication();
        if (current == null || !(current.getPrincipal() instanceof AppPasswordLogin)) {
            return;
        }
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new AppPasswordLogin(passwordHash), null, List.of()));
        SecurityContextHolder.setContext(context);
        new HttpSessionSecurityContextRepository().saveContext(context, request, response);
    }

    @Override
    public String getName() {
        return "appUser";
    }

    /** Keeps the hash out of logs that print the principal. */
    @Override
    public String toString() {
        return getName();
    }
}
