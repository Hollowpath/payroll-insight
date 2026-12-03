package com.portfolio.hrpayroll.identity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** Persistence entity for a login identity. Never returned by the API. */
@Entity
@Table(name = "user_identity")
public class UserIdentity {
    @Id
    public UUID id;
    @Column(nullable = false)
    public String email;
    @Column(name = "password_hash")   // null for a hosted account: it cannot sign in with a password
    public String passwordHash;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    public Role role;
    @Column(name = "employee_id")
    public UUID employeeId;
    @Column(name = "display_name")
    public String displayName;
    @Column(nullable = false)
    public boolean active = true;
    @Column(name = "created_at", nullable = false)
    public Instant createdAt;

    protected UserIdentity() {}

    public UserIdentity(UUID id, String email, String passwordHash, Role role, UUID employeeId,
                        String displayName, Instant createdAt) {
        this.id = id;
        this.email = email;
        this.passwordHash = passwordHash;
        this.role = role;
        this.employeeId = employeeId;
        this.displayName = displayName;
        this.createdAt = createdAt;
    }
}
