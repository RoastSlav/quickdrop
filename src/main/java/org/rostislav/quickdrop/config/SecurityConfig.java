package org.rostislav.quickdrop.config;

import org.rostislav.quickdrop.service.ApplicationSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authorization.AuthenticatedAuthorizationManager;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.*;
import org.springframework.security.web.header.writers.ContentSecurityPolicyHeaderWriter;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * Spring Security configuration for the application.
 *
 * <p>When {@code appPasswordEnabled} is set in application settings, all routes
 * except the login page, static assets, and share-download endpoints require
 * form-based authentication. When the setting is disabled, all requests are
 * permitted without authentication. This is re-evaluated on every request (not
 * baked in once at filter-chain build time) so a settings change takes effect
 * immediately, with no dependency on a config refresh rebuilding the chain.
 *
 * <p>CSRF protection uses a cookie-based token repository (readable by JavaScript).
 * {@code X-Frame-Options} is disabled; {@code Content-Security-Policy: frame-ancestors} is set
 * instead, per-route: {@code /admin/**} and the app-password login page get {@code 'none'} — no
 * legitimate embedding use case for either was ever found (checked git history, README, docs,
 * and the frontend for anything embed-aware; the permissive default traces to a single
 * undocumented commit) — everything else keeps {@code *}, since public file/share/paste pages
 * are plausibly meant to be embeddable and carry no session state a clickjack could exploit.
 *
 * <p>The session and CSRF cookies' {@code Secure} flag defaults to {@code request.isSecure()}
 * per request, which {@link TrustedProxySecureSchemeValve} corrects for a TLS-terminating
 * reverse proxy when either {@code trustedProxyEnabled} (only with a matching
 * {@code X-Forwarded-Proto} header) or {@code forceSecureCookiesEnabled} (unconditionally, for
 * a proxy that doesn't send that header) is on. Setting
 * {@code server.servlet.session.cookie.secure} as a startup property is a third, static way to
 * force the same outcome, for deployments that prefer env-var-managed config over a DB setting.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {
    private static final Logger logger = LoggerFactory.getLogger(SecurityConfig.class);

    /**
     * Routes that get {@code frame-ancestors 'none'} instead of the app-wide {@code *}: the
     * entire admin surface (covers its own {@code /admin/password} login), the site-wide
     * app-password login page, and the page that renders the admin login form itself
     * ({@code /password/admin} -- outside {@code /admin/**}, so it needs its own entry). A
     * framed login page, admin or app-wide, is exactly the clickjacking target CSP's
     * {@code frame-ancestors} exists to stop -- an invisible overlay tricking a real admin
     * into submitting a password into an attacker-controlled frame.
     */
    private static final String PASSWORD_LOGIN_PATH = "/password/login";

    private static final RequestMatcher RESTRICTED_FRAMING_ROUTES = new OrRequestMatcher(
            PathPatternRequestMatcher.pathPattern("/admin/**"),
            PathPatternRequestMatcher.pathPattern(PASSWORD_LOGIN_PATH),
            PathPatternRequestMatcher.pathPattern("/password/admin")
    );

    private final ApplicationSettingsService applicationSettingsService;
    private final ServerProperties serverProperties;

    @Value("${quickdrop.cors.allowed-origins:*}")
    private String corsAllowedOrigins;

    public SecurityConfig(ApplicationSettingsService applicationSettingsService, ServerProperties serverProperties) {
        this.applicationSettingsService = applicationSettingsService;
        this.serverProperties = serverProperties;
    }

    /**
     * Whether the app password is required is decided per-request by
     * {@link #appPasswordGate()}, not baked in at build time, so toggling the setting
     * takes effect on the very next request.
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http.authorizeHttpRequests(authz -> authz
                .requestMatchers(
                        PASSWORD_LOGIN_PATH,
                        "/favicon.ico",
                        "/error",
                        "/share/**",
                        "/file/share/**",
                        "/api/file/download/**",
                        "/css/**",
                        "/js/**",
                        "/images/**",
                        "/branding/**",
                        "/webjars/**"
                ).permitAll()
                .anyRequest().access(appPasswordGate())
        ).formLogin(form -> form
                .loginPage(PASSWORD_LOGIN_PATH)
                .permitAll()
                .failureUrl(PASSWORD_LOGIN_PATH + "?error")
                .defaultSuccessUrl("/", true)
        ).authenticationProvider(authenticationProvider());

        // Session cookie's own Secure flag (server.servlet.session.cookie.secure) is null
        // unless an admin sets it explicitly; when null, both this and the CSRF cookie below
        // already fall back to request.isSecure() per request on their own -- which
        // TrustedProxySecureSchemeValve (registered via trustedProxySecureSchemeCustomizer,
        // below) is what makes correct behind a reverse proxy. Only force an override here
        // when one is actually configured.
        CookieCsrfTokenRepository csrfTokenRepository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        Boolean cookieSecureOverride = serverProperties.getServlet().getSession().getCookie().getSecure();
        if (cookieSecureOverride != null) {
            csrfTokenRepository.setCookieCustomizer(builder -> builder.secure(cookieSecureOverride));
        }

        http.csrf(csrf -> csrf
                .csrfTokenRepository(csrfTokenRepository)
                .csrfTokenRequestHandler(new XorCsrfTokenRequestAttributeHandler())
        ).headers(headers -> headers
                .frameOptions(HeadersConfigurer.FrameOptionsConfig::disable)
                // ContentSecurityPolicyHeaderWriter only sets the header when the response
                // doesn't already carry one, so the restrictive, path-matched writer must run
                // BEFORE the permissive app-wide one -- first writer wins, not last.
                .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(
                        RESTRICTED_FRAMING_ROUTES,
                        new ContentSecurityPolicyHeaderWriter("frame-ancestors 'none';")))
                .addHeaderWriter(new ContentSecurityPolicyHeaderWriter("frame-ancestors *;"))
        ).cors(Customizer.withDefaults())
        // CsrfToken resolution is deferred by default (cookie only written once something
        // calls getToken()); our chunked responses can commit before Thymeleaf gets to it
        // deep in the page, so the cookie silently never gets set and CSRF validation then
        // 403s every state-changing request. Force eager resolution up front instead.
        .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class)
        .addFilterAfter(new StaleAppLoginFilter(applicationSettingsService), SecurityContextHolderFilter.class)
        .addFilterBefore(new AppPasswordRateLimitFilter(applicationSettingsService, PASSWORD_LOGIN_PATH),
                UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    /**
     * Registers {@link TrustedProxySecureSchemeValve} on the embedded Tomcat, so a
     * {@code trustedProxyEnabled} X-Forwarded-Proto match is visible to Tomcat's own
     * connector-level request — including its session-cookie-secure decision — not just to
     * Spring code reading {@code HttpServletRequest.isSecure()} through the Filter chain.
     */
    @Bean
    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> trustedProxySecureSchemeCustomizer() {
        return factory -> factory.addContextValves(new TrustedProxySecureSchemeValve(applicationSettingsService));
    }

    /**
     * Permits every request when the app password is disabled, otherwise defers to the
     * standard authenticated-session check. Reads
     * {@link ApplicationSettingsService#isAppPasswordEnabled()} fresh on every request
     * rather than once at filter-chain construction time.
     */
    @Bean
    public AuthorizationManager<RequestAuthorizationContext> appPasswordGate() {
        AuthorizationManager<RequestAuthorizationContext> authenticated = AuthenticatedAuthorizationManager.authenticated();
        return (authentication, context) -> applicationSettingsService.isAppPasswordEnabled()
                ? authenticated.authorize(authentication, context)
                : new AuthorizationDecision(true);
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        if ("*".equals(corsAllowedOrigins)) {
            // Wildcard origin is incompatible with credentials=true; use open/anonymous CORS.
            configuration.addAllowedOriginPattern("*");
            configuration.setAllowCredentials(false);
        } else {
            for (String origin : corsAllowedOrigins.split(",")) {
                configuration.addAllowedOrigin(origin.trim());
            }
            configuration.setAllowCredentials(true);
        }
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(Arrays.asList("Authorization", "Content-Type", "X-CSRF-TOKEN", "X-XSRF-TOKEN"));
        configuration.setExposedHeaders(Arrays.asList("Authorization", "Content-Disposition"));

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    /** Validates the site-wide app password stored as a BCrypt hash in application settings. */
    @Bean
    public AuthenticationProvider authenticationProvider() {
        return new AuthenticationProvider() {
            @Override
            public Authentication authenticate(Authentication authentication) throws AuthenticationException {
                String providedPassword = (String) authentication.getCredentials();
                String passwordHash = applicationSettingsService.getAppPasswordHash();
                if (providedPassword != null && BCrypt.checkpw(providedPassword, passwordHash)) {
                    logger.info("Valid login - {}", authentication.getDetails());
                    return new UsernamePasswordAuthenticationToken(new AppPasswordLogin(passwordHash), providedPassword, List.of());
                } else {
                    logger.warn("Invalid password provided - {}", authentication.getDetails());
                    throw new BadCredentialsException("Invalid password");
                }
            }

            @Override
            public boolean supports(Class<?> authentication) {
                return UsernamePasswordAuthenticationToken.class.isAssignableFrom(authentication);
            }
        };
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /** Signs out, before authorization, any login whose app password has since been changed. */
    private static final class StaleAppLoginFilter extends OncePerRequestFilter {
        private final ApplicationSettingsService applicationSettingsService;

        private StaleAppLoginFilter(ApplicationSettingsService applicationSettingsService) {
            this.applicationSettingsService = applicationSettingsService;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
                throws ServletException, IOException {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null && authentication.getPrincipal() instanceof AppPasswordLogin login
                    && !login.passwordHash().equals(applicationSettingsService.getAppPasswordHash())) {
                SecurityContextHolder.clearContext();
            }
            filterChain.doFilter(request, response);
        }
    }

    /**
     * Forces the deferred {@link CsrfToken} to resolve on every request, guaranteeing
     * {@link CookieCsrfTokenRepository} writes the XSRF-TOKEN cookie before the response
     * can commit. See the comment on {@link #securityFilterChain} for why this is needed.
     */
    private static final class CsrfCookieFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
                throws ServletException, IOException {
            CsrfToken csrfToken = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
            if (csrfToken != null) {
                csrfToken.getToken();
            }
            filterChain.doFilter(request, response);
        }
    }
}
