package com.resolvos.customer;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

@Transactional(readOnly = true) // opens a transaction, without which row-level security hides every row
public interface TransactionRepository extends JpaRepository<Transaction, UUID> {
    List<Transaction> findByCustomerIdOrderByOccurredAtDesc(UUID customerId);
}
