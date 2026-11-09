package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.identity.Role;
import java.util.UUID;

/** Who the caller is, for role-appropriate navigation. Contains no sensitive profile fields. */
public record MeView(UUID userId, Role role, String displayName, UUID employeeId, String employeeNo) {}
