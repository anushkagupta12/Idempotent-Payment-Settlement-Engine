package com.paymentengine.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record CreatePaymentRequest(
        @NotBlank @Size(max = 64) String sourceAccountId,
        @NotBlank @Size(max = 64) String targetAccountId,
        @Positive long amountCents
) {
}
