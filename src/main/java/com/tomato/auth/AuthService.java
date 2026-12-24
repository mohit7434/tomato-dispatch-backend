package com.tomato.auth;

import com.tomato.auth.AuthDtos.LoginRequest;
import com.tomato.auth.AuthDtos.RegisterRequest;
import com.tomato.auth.AuthDtos.TokenResponse;
import com.tomato.common.error.ApiException;
import com.tomato.customer.CustomerAddressService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;

@Service
public class AuthService {

    private final UserService users;
    private final CustomerAddressService customers;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final JwtProperties jwtProps;
    private final TransactionTemplate tx;

    /** Compared against when the email is unknown, so a wrong email and a wrong password take the same time. */
    private final String dummyHash;

    public AuthService(UserService users, CustomerAddressService customers, PasswordEncoder encoder,
                       JwtService jwt, JwtProperties jwtProps, TransactionTemplate tx) {
        this.users = users;
        this.customers = customers;
        this.encoder = encoder;
        this.jwt = jwt;
        this.jwtProps = jwtProps;
        this.tx = tx;
        this.dummyHash = encoder.encode("timing-equalizer-not-a-real-password");
    }

    /** Customers only. Restaurants and riders are created by an admin. */
    public TokenResponse register(RegisterRequest req) {
        if (users.findByEmail(req.email()).isPresent()) {
            throw emailTaken();
        }
        try {
            User user = tx.execute(status -> {
                User created = users.create(req.email(), encoder.encode(req.password()), Role.CUSTOMER);
                customers.createProfile(created.id(), req.name().trim(), req.phone().trim(),
                        req.addressText().trim(), req.lat(), req.lng());
                return created;
            });
            return tokensFor(user);
        } catch (DuplicateKeyException race) {
            // Two sign-ups with the same email at the same moment: the database unique key decides.
            throw emailTaken();
        }
    }

    /** Any role. The same 401 for an unknown email and a wrong password, so accounts can't be probed. */
    public TokenResponse login(LoginRequest req) {
        Optional<User> user = users.findByEmail(req.email());
        String hash = user.map(User::passwordHash).orElse(dummyHash);
        boolean matches = encoder.matches(req.password(), hash);
        if (user.isEmpty() || !matches) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Email or password is incorrect");
        }
        return tokensFor(user.get());
    }

    /** Exchanges a valid refresh token for a new pair. The role is re-read, so a changed role takes effect. */
    public TokenResponse refresh(String refreshToken) {
        JwtService.VerifiedToken verified;
        try {
            verified = jwt.verify(refreshToken, TokenType.REFRESH);
        } catch (InvalidTokenException e) {
            throw invalidRefresh();
        }
        User user = users.findById(verified.userId()).orElseThrow(AuthService::invalidRefresh);
        return tokensFor(user);
    }

    private TokenResponse tokensFor(User user) {
        return new TokenResponse(
                jwt.issueAccessToken(user),
                jwt.issueRefreshToken(user),
                "Bearer",
                jwtProps.accessTtl().toSeconds(),
                user.id(),
                user.role());
    }

    private static ApiException emailTaken() {
        return new ApiException(HttpStatus.CONFLICT, "EMAIL_TAKEN", "An account with this email already exists");
    }

    private static ApiException invalidRefresh() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "Refresh token is invalid or expired");
    }
}
