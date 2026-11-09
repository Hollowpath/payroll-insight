package com.portfolio.hrpayroll.identity;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserIdentityRepository extends JpaRepository<UserIdentity, UUID> {
    Optional<UserIdentity> findByEmail(String email);
    Optional<UserIdentity> findByEmployeeId(UUID employeeId);
    boolean existsByRoleAndActiveTrue(Role role);
    java.util.List<UserIdentity> findByEmployeeIdIn(java.util.Collection<UUID> employeeIds);
}
