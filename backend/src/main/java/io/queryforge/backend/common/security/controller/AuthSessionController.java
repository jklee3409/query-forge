package io.queryforge.backend.common.security.controller;

import io.queryforge.backend.common.security.model.AccessCredentials;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class AuthSessionController {

    private final AccessCredentials credentials;

    @GetMapping("/api/auth/session")
    public SessionResponse session() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        boolean authenticated = authentication != null && !(authentication instanceof AnonymousAuthenticationToken);
        return new SessionResponse(
                authenticated, authenticated ? authentication.getName() : null, credentials.loginConfigured());
    }

    public record SessionResponse(boolean authenticated, String username, boolean loginConfigured) {
    }
}
