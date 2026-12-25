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

    /**
     * OFFLINE -> AVAILABLE only. Never touches a rider who is already online, so it can't
     * undo capacity or assignment state. Returns true if the rider just came online.
     */
    public boolean markOnlineIfOffline(UUID id) {
        return jdbc.sql("UPDATE riders SET status = 'AVAILABLE' WHERE id = :id AND status = 'OFFLINE'")
                .param("id", id)
                .update() == 1;
    }

    /** AVAILABLE -> OFFLINE only. Returns true if this call took the rider offline. */
    public boolean markOfflineIfAvailable(UUID id) {
        return jdbc.sql("UPDATE riders SET status = 'OFFLINE' WHERE id = :id AND status = 'AVAILABLE'")
                .param("id", id)
                .update() == 1;
    }

    public record RiderProfile(UUID id, String email, String status, int capacity, int active) {
    }

    public Optional<RiderProfile> findProfile(UUID id) {
        return jdbc.sql("""
                SELECT r.id, u.email, r.status, r.capacity, r.active
                FROM riders r JOIN users u ON u.id = r.id
                WHERE r.id = :id""")
                .param("id", id)
                .query((rs, rowNum) -> new RiderProfile(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("status"),
                        rs.getInt("capacity"),
                        rs.getInt("active")))
                .optional();
    }

    /** Locks the rider row. Take it after any order and offer locks the caller holds. */
    public Optional<Rider> lockById(UUID id) {
        return jdbc.sql("SELECT id, status, capacity, active FROM riders WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query((rs, rowNum) -> new Rider(
                        rs.getObject("id", UUID.class),
                        rs.getString("status"),
                        rs.getInt("capacity"),
                        rs.getInt("active")))
                .optional();
    }

    /**
     * Takes one delivery slot, only if the rider is online and has room.
     * Backed by CHECK (active <= capacity), so even a bug here can't overfill a rider.
     */
    public boolean takeSlot(UUID id) {
        return jdbc.sql("""
                UPDATE riders SET active = active + 1
                WHERE id = :id AND status = 'AVAILABLE' AND active + 1 <= capacity""")
                .param("id", id)
                .update() == 1;
    }

    /** Gives one delivery slot back. Never below zero (also guarded by CHECK active >= 0). */
    public boolean releaseSlot(UUID id) {
        return jdbc.sql("UPDATE riders SET active = active - 1 WHERE id = :id AND active > 0")
                .param("id", id)
                .update() == 1;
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
