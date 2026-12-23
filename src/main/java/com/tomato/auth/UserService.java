package com.tomato.auth;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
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
        jdbc.sql("""
                INSERT INTO users (id, email, password_hash, role, created_at)
                VALUES (:id, :email, :passwordHash, :role, :createdAt)""")
                .param("id", id)
                .param("email", email)
                .param("passwordHash", passwordHash)
                .param("role", role.name())
                .param("createdAt", createdAt.atOffset(ZoneOffset.UTC))
                .update();
        return new User(id, email, passwordHash, role, createdAt);
    }
}
