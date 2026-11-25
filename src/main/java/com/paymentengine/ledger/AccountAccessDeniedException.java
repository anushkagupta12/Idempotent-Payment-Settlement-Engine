package com.paymentengine.ledger;

/** Own type (not Spring Security's AccessDeniedException) so the MVC advice can map it to 403. */
public class AccountAccessDeniedException extends RuntimeException {
    public AccountAccessDeniedException(String accountId) {
        super("Not authorized to move funds from account " + accountId);
    }
}
