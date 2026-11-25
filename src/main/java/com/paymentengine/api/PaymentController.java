package com.paymentengine.api;

import com.paymentengine.model.PaymentResponse;
import com.paymentengine.service.PaymentService;
import com.paymentengine.service.PaymentView;
import com.paymentengine.service.ReconciliationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@Validated
public class PaymentController {

    private final PaymentService paymentService;
    private final ReconciliationService reconciliation;

    public PaymentController(PaymentService paymentService, ReconciliationService reconciliation) {
        this.paymentService = paymentService;
        this.reconciliation = reconciliation;
    }

    @PostMapping("/payments")
    public ResponseEntity<PaymentResponse> createPayment(
            Authentication auth,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 128) String idempotencyKey,
            @Valid @RequestBody CreatePaymentRequest request) {

        PaymentResponse response = paymentService.processPayment(
                auth.getName(), idempotencyKey,
                request.sourceAccountId(), request.targetAccountId(), request.amountCents());

        HttpStatus status = switch (response.status()) {
            case COMPLETED -> response.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
            case FAILED -> HttpStatus.UNPROCESSABLE_ENTITY;
            default -> HttpStatus.ACCEPTED;
        };
        return ResponseEntity.status(status).body(response);
    }

    @GetMapping("/payments/{id}")
    public ResponseEntity<PaymentView> getPayment(@PathVariable String id, Authentication auth) {
        boolean admin = auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));
        // 404 (not 403) for payments the caller doesn't own, so ids can't be probed.
        return paymentService.getPayment(id, auth.getName(), admin)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** Ledger invariants: global net, per-transaction balance, COMPLETED-without-ledger. */
    @GetMapping("/admin/reconciliation")
    public ReconciliationService.Report reconcile() {
        return reconciliation.reconcile();
    }
}
