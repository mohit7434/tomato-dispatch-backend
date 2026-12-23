package com.tomato.eval;

import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(prefix = "tomato.eval", name = "enabled", havingValue = "true")
public class EvalController {

    private final EvalService eval;

    public EvalController(EvalService eval) {
        this.eval = eval;
    }

    @PostMapping("/actors")
    public EvalService.ActorsResponse seedActors(@Valid @RequestBody EvalService.ActorsRequest request) {
        return eval.seed(request);
    }
}
