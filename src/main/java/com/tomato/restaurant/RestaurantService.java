package com.tomato.restaurant;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

@Service
public class RestaurantService {

    private final JdbcClient jdbc;

    public RestaurantService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void create(UUID id, String name, double lat, double lng, boolean open) {
        jdbc.sql("""
                INSERT INTO restaurants (id, name, is_open, lat, lng)
                VALUES (:id, :name, :open, :lat, :lng)""")
                .param("id", id)
                .param("name", name)
                .param("open", open)
                .param("lat", lat)
                .param("lng", lng)
                .update();
    }

    public void setOpen(UUID id, boolean open) {
        jdbc.sql("UPDATE restaurants SET is_open = :open WHERE id = :id")
                .param("open", open)
                .param("id", id)
                .update();
    }

    public record RestaurantProfile(UUID id, String email, String name, boolean open, double lat, double lng) {
    }

    /** Browsing list: open restaurants only unless includeClosed, by name. */
    public java.util.List<Restaurant> list(boolean includeClosed, int limit, int offset) {
        return jdbc.sql("""
                SELECT id, name, is_open, lat, lng FROM restaurants
                WHERE (:includeClosed OR is_open)
                ORDER BY name, id
                LIMIT :limit OFFSET :offset""")
                .param("includeClosed", includeClosed)
                .param("limit", limit)
                .param("offset", offset)
                .query((rs, rowNum) -> new Restaurant(
                        rs.getObject("id", UUID.class),
                        rs.getString("name"),
                        rs.getBoolean("is_open"),
                        rs.getDouble("lat"),
                        rs.getDouble("lng")))
                .list();
    }

    public Optional<RestaurantProfile> findProfile(UUID id) {
        return jdbc.sql("""
                SELECT r.id, u.email, r.name, r.is_open, r.lat, r.lng
                FROM restaurants r JOIN users u ON u.id = r.id
                WHERE r.id = :id""")
                .param("id", id)
                .query((rs, rowNum) -> new RestaurantProfile(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("name"),
                        rs.getBoolean("is_open"),
                        rs.getDouble("lat"),
                        rs.getDouble("lng")))
                .optional();
    }

    public Optional<Restaurant> findById(UUID id) {
        return jdbc.sql("SELECT id, name, is_open, lat, lng FROM restaurants WHERE id = :id")
                .param("id", id)
                .query((rs, rowNum) -> new Restaurant(
                        rs.getObject("id", UUID.class),
                        rs.getString("name"),
                        rs.getBoolean("is_open"),
                        rs.getDouble("lat"),
                        rs.getDouble("lng")))
                .optional();
    }
}
