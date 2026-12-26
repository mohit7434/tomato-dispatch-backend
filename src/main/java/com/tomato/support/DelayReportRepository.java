package com.tomato.support;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public class DelayReportRepository {

    private final JdbcClient jdbc;

    public DelayReportRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record DelayReport(long id, UUID orderId, String reason, int stageMinutes, String detail,
                              Instant firstDetectedAt, Instant lastSeenAt, Instant resolvedAt) {
    }

    /** Opens a report, or refreshes the open one for the same order and reason. */
    public void upsertOpen(UUID orderId, DelayReason reason, long stageMinutes, String detail) {
        jdbc.sql("""
                INSERT INTO delay_reports (order_id, reason, stage_minutes, detail)
                VALUES (:orderId, :reason, :minutes, :detail)
                ON CONFLICT (order_id, reason) WHERE resolved_at IS NULL
                DO UPDATE SET stage_minutes = EXCLUDED.stage_minutes, detail = EXCLUDED.detail, last_seen_at = now()""")
                .param("orderId", orderId)
                .param("reason", reason.name())
                .param("minutes", (int) Math.min(Integer.MAX_VALUE, stageMinutes))
                .param("detail", detail)
                .update();
    }

    /** Closes the order's open reports, except one reason (null closes all). */
    public void resolveOthers(UUID orderId, DelayReason keep) {
        jdbc.sql("""
                UPDATE delay_reports SET resolved_at = now()
                WHERE order_id = :orderId AND resolved_at IS NULL
                  AND (CAST(:keep AS TEXT) IS NULL OR reason <> :keep)""")
                .param("orderId", orderId)
                .param("keep", keep == null ? null : keep.name())
                .update();
    }

    /** Closes open reports of orders that have finished (delivered or cancelled). */
    public int resolveFinished() {
        return jdbc.sql("""
                UPDATE delay_reports d SET resolved_at = now()
                FROM orders o
                WHERE d.order_id = o.id AND d.resolved_at IS NULL AND o.status IN ('DELIVERED', 'CANCELLED')""")
                .update();
    }

    public List<DelayReport> list(boolean openOnly, String reason, int limit, int offset) {
        return jdbc.sql("""
                SELECT id, order_id, reason, stage_minutes, detail, first_detected_at, last_seen_at, resolved_at
                FROM delay_reports
                WHERE (NOT :openOnly OR resolved_at IS NULL)
                  AND (CAST(:reason AS TEXT) IS NULL OR reason = :reason)
                ORDER BY first_detected_at DESC, id DESC
                LIMIT :limit OFFSET :offset""")
                .param("openOnly", openOnly)
                .param("reason", reason)
                .param("limit", limit)
                .param("offset", offset)
                .query((rs, n) -> new DelayReport(
                        rs.getLong("id"),
                        rs.getObject("order_id", UUID.class),
                        rs.getString("reason"),
                        rs.getInt("stage_minutes"),
                        rs.getString("detail"),
                        rs.getObject("first_detected_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("last_seen_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("resolved_at", OffsetDateTime.class) == null ? null
                                : rs.getObject("resolved_at", OffsetDateTime.class).toInstant()))
                .list();
    }
}
