package com.tomato.support;

import com.tomato.support.DelayReportRepository.DelayReport;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Ops view of delays. Admin only (SecurityConfig: /api/admin/**). */
@RestController
public class DelayReportController {

    private final DelayReportRepository reports;

    public DelayReportController(DelayReportRepository reports) {
        this.reports = reports;
    }

    public record Page(List<DelayReport> items, int limit, int offset) {
    }

    /** Open delays by default; ?open=false includes resolved ones. ?reason=NO_RIDER filters. */
    @GetMapping("/api/admin/delay-reports")
    public Page list(@RequestParam(defaultValue = "true") boolean open,
                     @RequestParam(required = false) DelayReason reason,
                     @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit,
                     @RequestParam(defaultValue = "0") @Min(0) int offset) {
        return new Page(reports.list(open, reason == null ? null : reason.name(), limit, offset), limit, offset);
    }
}
