package com.tomato.support;

import com.tomato.auth.Role;
import com.tomato.support.SupportDtos.AskRequest;
import com.tomato.support.SupportDtos.SupportAnswer;
import com.tomato.support.SupportTools.Caller;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** PDF contract: POST /api/support/ask. Customers about their own orders, admins about any. */
@RestController
public class SupportController {

    private final SupportService support;

    public SupportController(SupportService support) {
        this.support = support;
    }

    @PostMapping("/api/support/ask")
    public SupportAnswer ask(Authentication auth, @Valid @RequestBody AskRequest request) {
        Jwt jwt = (Jwt) auth.getPrincipal();
        Caller caller = new Caller(UUID.fromString(jwt.getSubject()), Role.valueOf(jwt.getClaimAsString("role")));
        return support.ask(caller, request);
    }
}
