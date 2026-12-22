package com.banking.transactionsservice.payees;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PayeeRepository extends JpaRepository<Payee, UUID> {
    List<Payee> findByUserIdOrderByNameAscCreatedAtAsc(long userId);

    Optional<Payee> findByIdAndUserId(UUID id, long userId);
}
