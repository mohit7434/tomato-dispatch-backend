package com.tomato.surge;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Ops view of surge. Admin only (SecurityConfig: /api/admin/**). */
@RestController
public class SurgeController {

    private final SurgeService surge;

    public SurgeController(SurgeService surge) {
        this.surge = surge;
    }

    public record SurgeView(List<SurgeService.Cell> cells) {
    }

    @GetMapping("/api/admin/surge")
    public SurgeView cells() {
        return new SurgeView(surge.cells());
    }
}
