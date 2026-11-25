package com.paymentengine.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentengine.model.PaymentTransaction;

import java.util.LinkedHashMap;
import java.util.Map;

/** Builds the JSON payloads written to the outbox. */
public final class PaymentEvents {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PaymentEvents() {}

    public static String completed(PaymentTransaction p) {
        return build("PaymentCompleted", p, null);
    }

    public static String failed(PaymentTransaction p, String reason) {
        return build("PaymentFailed", p, reason);
    }

    private static String build(String type, PaymentTransaction p, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eventType", type);
        m.put("paymentId", p.getId().toString());
        m.put("sourceAccountId", p.getSourceAccountId());
        m.put("targetAccountId", p.getTargetAccountId());
        m.put("amountCents", p.getAmountCents());
        m.put("status", p.getStatus().name());
        if (reason != null) m.put("reason", reason);
        try {
            return MAPPER.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
