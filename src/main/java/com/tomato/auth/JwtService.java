package com.tomato.auth;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * Issues and verifies HS256 access and refresh tokens.
 * The subject is the user id, the "role" claim is the role, and the "type" claim
 * stops a refresh token from being accepted as an access token.
 */
@Service
public class JwtService {

    private static final String CLAIM_ROLE = "role";
    private static final String CLAIM_TYPE = "type";

    private final JwtProperties props;
    private final MACSigner signer;
    private final MACVerifier verifier;

    public JwtService(JwtProperties props) throws JOSEException {
        this.props = props;
        byte[] key = props.secret().getBytes(StandardCharsets.UTF_8);
        this.signer = new MACSigner(key);
        this.verifier = new MACVerifier(key);
    }

    public String issueAccessToken(User user) {
        return issue(user, TokenType.ACCESS, props.accessTtl());
    }

    public String issueRefreshToken(User user) {
        return issue(user, TokenType.REFRESH, props.refreshTtl());
    }

    /**
     * A STREAM token: lets a browser open one order's tracking stream with ?token=.
     * Accepted nowhere else (the main decoder only takes ACCESS tokens).
     */
    public String issueStreamToken(UUID userId, Role role, UUID orderId, Duration ttl) {
        return sign(userId, role, TokenType.STREAM, ttl, orderId);
    }

    public VerifiedToken verify(String token, TokenType expectedType) {
        try {
            SignedJWT jwt = SignedJWT.parse(token);
            if (!jwt.verify(verifier)) {
                throw new InvalidTokenException("Invalid token signature");
            }
            JWTClaimsSet claims = jwt.getJWTClaimsSet();

            Date expiry = claims.getExpirationTime();
            if (expiry == null || expiry.toInstant().isBefore(Instant.now())) {
                throw new InvalidTokenException("Token has expired");
            }

            String type = claims.getStringClaim(CLAIM_TYPE);
            if (type == null || !type.equals(expectedType.name())) {
                throw new InvalidTokenException("Wrong token type");
            }

            String role = claims.getStringClaim(CLAIM_ROLE);
            if (role == null || claims.getSubject() == null) {
                throw new InvalidTokenException("Token is missing claims");
            }
            return new VerifiedToken(UUID.fromString(claims.getSubject()), Role.valueOf(role));
        } catch (ParseException | JOSEException | IllegalArgumentException e) {
            throw new InvalidTokenException("Invalid token", e);
        }
    }

    private String issue(User user, TokenType type, Duration ttl) {
        return sign(user.id(), user.role(), type, ttl, null);
    }

    private String sign(UUID subject, Role role, TokenType type, Duration ttl, UUID orderId) {
        Instant now = Instant.now();
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                .subject(subject.toString())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(ttl)))
                .claim(CLAIM_ROLE, role.name())
                .claim(CLAIM_TYPE, type.name());
        if (orderId != null) {
            builder.claim("order_id", orderId.toString());
        }
        JWTClaimsSet claims = builder.build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        try {
            jwt.sign(signer);
        } catch (JOSEException e) {
            throw new IllegalStateException("Could not sign token", e);
        }
        return jwt.serialize();
    }

    public record VerifiedToken(UUID userId, Role role) {
    }
}
