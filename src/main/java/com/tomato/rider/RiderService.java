package com.tomato.rider;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

@Service
public class RiderService {

    private final JdbcClient jdbc;

    public RiderService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Creates a rider that is AVAILABLE with no active orders. */
    public void create(UUID id, int capacity) {
        jdbc.sql("""
                INSERT INTO riders (id, status, capacity, active)
                VALUES (:id, 'AVAILABLE', :capacity, 0)""")
                .param("id", id)
                .param("capacity", capacity)
                .update();
    }

    /** Admin-created rider: OFFLINE until their first location ping brings them online. */
    public void createOffline(UUID id, int capacity) {
        jdbc.sql("""
                INSERT INTO riders (id, status, capacity, active)
                VALUES (:id, 'OFFLINE', :capacity, 0)""")
                .param("id", id)
                .param("capacity", capacity)
                .update();
    }

    public Optional<Rider> findById(UUID id) {
        return jdbc.sql("SELECT id, status, capacity, active FROM riders WHERE id = :id")
                .param("id", id)
                .query((rs, rowNum) -> new Rider(
                        rs.getObject("id", UUID.class),
                        rs.getString("status"),
                        rs.getInt("capacity"),
                        rs.getInt("active")))
                .optional();
    }
}
