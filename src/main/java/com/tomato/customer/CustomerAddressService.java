package com.tomato.customer;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

@Service
public class CustomerAddressService {

    private final JdbcClient jdbc;

    public CustomerAddressService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void create(UUID customerId, String addressText, double lat, double lng) {
        jdbc.sql("""
                INSERT INTO customers (id, address_text, lat, lng)
                VALUES (:id, :addressText, :lat, :lng)""")
                .param("id", customerId)
                .param("addressText", addressText)
                .param("lat", lat)
                .param("lng", lng)
                .update();
    }

    /** Self-registered customer: profile and the single delivery address together. */
    public void createProfile(UUID customerId, String name, String phone,
                              String addressText, double lat, double lng) {
        jdbc.sql("""
                INSERT INTO customers (id, name, phone, address_text, lat, lng)
                VALUES (:id, :name, :phone, :addressText, :lat, :lng)""")
                .param("id", customerId)
                .param("name", name)
                .param("phone", phone)
                .param("addressText", addressText)
                .param("lat", lat)
                .param("lng", lng)
                .update();
    }

    public record CustomerProfile(UUID id, String email, String name, String phone,
                                  String addressText, double lat, double lng) {
    }

    public Optional<CustomerProfile> findProfile(UUID customerId) {
        return jdbc.sql("""
                SELECT c.id, u.email, c.name, c.phone, c.address_text, c.lat, c.lng
                FROM customers c JOIN users u ON u.id = c.id
                WHERE c.id = :id""")
                .param("id", customerId)
                .query((rs, rowNum) -> new CustomerProfile(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("name"),
                        rs.getString("phone"),
                        rs.getString("address_text"),
                        rs.getDouble("lat"),
                        rs.getDouble("lng")))
                .optional();
    }

    /** Replaces the profile and the single delivery address. Past orders keep their own drop-off point. */
    public int updateProfile(UUID customerId, String name, String phone, String addressText, double lat, double lng) {
        return jdbc.sql("""
                UPDATE customers
                SET name = :name, phone = :phone, address_text = :addressText, lat = :lat, lng = :lng
                WHERE id = :id""")
                .param("name", name)
                .param("phone", phone)
                .param("addressText", addressText)
                .param("lat", lat)
                .param("lng", lng)
                .param("id", customerId)
                .update();
    }

    public Optional<CustomerAddress> findByCustomerId(UUID customerId) {
        return jdbc.sql("SELECT id, address_text, lat, lng FROM customers WHERE id = :id")
                .param("id", customerId)
                .query((rs, rowNum) -> new CustomerAddress(
                        rs.getObject("id", UUID.class),
                        rs.getString("address_text"),
                        rs.getDouble("lat"),
                        rs.getDouble("lng")))
                .optional();
    }
}
