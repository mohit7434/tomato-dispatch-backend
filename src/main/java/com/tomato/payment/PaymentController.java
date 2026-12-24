package com.tomato.payment;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.payment.PaymentDtos.InitiateRequest;
import com.tomato.payment.PaymentDtos.InitiateResult;
import com.tomato.payment.PaymentDtos.PaymentView;
import com.tomato.payment.PaymentDtos.RefundRequest;
import com.tomato.payment.PaymentDtos.SimulateRequest;
import com.tomato.payment.PaymentDtos.StatusView;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/payments")
public class PaymentController {

    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    /** Customer starts paying for their own order. */
    @PostMapping("/{orderId}/initiate")
    public ResponseEntity<PaymentView> initiate(Authentication auth, @PathVariable UUID orderId,
                                                @Valid @RequestBody InitiateRequest request) {
        InitiateResult result = payments.initiate(orderId, callerId(auth), request.paymentMethod());
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.payment());
    }

    @GetMapping("/{paymentId}")
    public PaymentView get(Authentication auth, @PathVariable UUID paymentId) {
        return payments.get(paymentId, callerId(auth), roleOf(auth));
    }

    @GetMapping("/{paymentId}/status")
    public StatusView status(Authentication auth, @PathVariable UUID paymentId) {
        return payments.status(paymentId, callerId(auth), roleOf(auth));
    }

    @GetMapping("/order/{orderId}")
    public List<PaymentView> history(Authentication auth, @PathVariable UUID orderId) {
        return payments.history(orderId, callerId(auth), roleOf(auth));
    }

    /** Testing only (EVAL_ENABLED=true): tells the mock gateway what result to produce. */
    @PostMapping("/{paymentId}/simulate")
    public PaymentView simulate(Authentication auth, @PathVariable UUID paymentId,
                                @Valid @RequestBody SimulateRequest request) {
        return payments.simulate(paymentId, callerId(auth), roleOf(auth), request.outcome());
    }

    /** Admin only. */
    @PostMapping("/{paymentId}/refund")
    public PaymentView refund(Authentication auth, @PathVariable UUID paymentId,
                              @RequestBody(required = false) @Valid RefundRequest request) {
        String reason = request == null ? null : request.reason();
        return payments.refund(paymentId, callerId(auth), roleOf(auth), reason);
    }

    private static UUID callerId(Authentication auth) {
        return UUID.fromString(auth.getName());
    }

    private static Role roleOf(Authentication auth) {
        return auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(a -> a.startsWith("ROLE_"))
                .map(a -> Role.valueOf(a.substring("ROLE_".length())))
                .findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "No role on token"));
    }
}
