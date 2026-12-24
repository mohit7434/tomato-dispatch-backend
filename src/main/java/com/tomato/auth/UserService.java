package com.tomato.auth;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Service
public class UserService {

    private final JdbcClient jdbc;

    public UserService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public User create(String email, String passwordHash, Role role) {
        UUID id = UUID.randomUUID();
        Instant createdAt = Instant.now();
        String normalized = normalize(email);
        jdbc.sql("""
                INSERT INTO users (id, email, password_hash, role, created_at)
                VALUES (:id, :email, :passwordHash, :role, :createdAt)""")
                .param("id", id)
                .param("email", normalized)
                .param("passwordHash", passwordHash)
                .param("role", role.name())
                .param("createdAt", createdAt.atOffset(ZoneOffset.UTC))
                .update();
        return new User(id, normalized, passwordHash, role, createdAt);
    }

    public Optional<User> findByEmail(String email) {
        return jdbc.sql("SELECT id, email, password_hash, role, created_at FROM users WHERE email = :email")
                .param("email", normalize(email))
                .query(UserService::map)
                .optional();
    }

    public Optional<User> findById(UUID id) {
        return jdbc.sql("SELECT id, email, password_hash, role, created_at FROM users WHERE id = :id")
                .param("id", id)
                .query(UserService::map)
                .optional();
    }

    public static String normalize(String email) {
        return email == null ? null : email.trim().toLowerCase(Locale.ROOT);
    }

    private static User map(ResultSet rs, int rowNum) throws SQLException {
        return new User(
                rs.getObject("id", UUID.class),
                rs.getString("email"),
                rs.getString("password_hash"),
                Role.valueOf(rs.getString("role")),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
