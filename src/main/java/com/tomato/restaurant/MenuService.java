package com.tomato.restaurant;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Menu items. Prices are in paise. Items are never hard-deleted: past orders keep a
 * snapshot of name and price, and a hidden item (available = false) can be re-enabled.
 */
@Service
public class MenuService {

    private final JdbcClient jdbc;

    public MenuService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record MenuItemRow(UUID id, UUID restaurantId, String name, long price, boolean available) {
    }

    private static final String COLUMNS = "SELECT id, restaurant_id, name, price_cents, available FROM menu_items";

    /** Customers see only available items. */
    public List<MenuItemRow> listAvailable(UUID restaurantId) {
        return jdbc.sql(COLUMNS + " WHERE restaurant_id = :rid AND available ORDER BY name, id")
                .param("rid", restaurantId)
                .query(MenuService::map)
                .list();
    }

    /** The restaurant sees everything, including hidden items. */
    public List<MenuItemRow> listAll(UUID restaurantId) {
        return jdbc.sql(COLUMNS + " WHERE restaurant_id = :rid ORDER BY name, id")
                .param("rid", restaurantId)
                .query(MenuService::map)
                .list();
    }

    public MenuItemRow create(UUID restaurantId, String name, long price, boolean available) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO menu_items (id, restaurant_id, name, price_cents, available)
                VALUES (:id, :rid, :name, :price, :available)""")
                .param("id", id)
                .param("rid", restaurantId)
                .param("name", name)
                .param("price", price)
                .param("available", available)
                .update();
        return new MenuItemRow(id, restaurantId, name, price, available);
    }

    /** Updates only an item that belongs to this restaurant. Empty if not found or not theirs. */
    public Optional<MenuItemRow> update(UUID restaurantId, UUID itemId, String name, long price, boolean available) {
        int n = jdbc.sql("""
                UPDATE menu_items SET name = :name, price_cents = :price, available = :available
                WHERE id = :id AND restaurant_id = :rid""")
                .param("name", name)
                .param("price", price)
                .param("available", available)
                .param("id", itemId)
                .param("rid", restaurantId)
                .update();
        return n == 0 ? Optional.empty() : Optional.of(new MenuItemRow(itemId, restaurantId, name, price, available));
    }

    /** Soft delete. Returns false if the item is not found or not theirs. */
    public boolean hide(UUID restaurantId, UUID itemId) {
        return jdbc.sql("UPDATE menu_items SET available = false WHERE id = :id AND restaurant_id = :rid")
                .param("id", itemId)
                .param("rid", restaurantId)
                .update() == 1;
    }

    private static MenuItemRow map(ResultSet rs, int rowNum) throws SQLException {
        return new MenuItemRow(
                rs.getObject("id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getString("name"),
                rs.getLong("price_cents"),
                rs.getBoolean("available"));
    }
}
