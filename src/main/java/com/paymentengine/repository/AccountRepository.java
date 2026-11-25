package com.paymentengine.repository;

import com.paymentengine.model.Account;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data JPA generates the implementation of this interface at
 * startup -- no SQL written by hand. findById/save/etc. all become real
 * Postgres queries. This is the direct replacement for the plain-Java
 * prototype's AccountStore (a ConcurrentHashMap).
 */
public interface AccountRepository extends JpaRepository<Account, String> {
}
