package com.paymentengine.ledger;

public class InsufficientFundsException extends RuntimeException {
    public InsufficientFundsException(String accountId, long requested, long available) {
        super(String.format("Account %s has insufficient funds: requested %d cents, available %d cents",
                accountId, requested, available));
    }
}
