package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.identity.UserIdentity;
import com.portfolio.hrpayroll.identity.UserIdentityRepository;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MeService {
    private final UserIdentityRepository identities;
    private final EmployeeRepository employees;

    public MeService(UserIdentityRepository identities, EmployeeRepository employees) {
        this.identities = identities;
        this.employees = employees;
    }

    @Transactional(readOnly = true)
    public MeView forUser(UUID userId) {
        UserIdentity identity = identities.findById(userId).orElseThrow(() -> new NotFoundException("Unknown user."));
        return forIdentity(identity);
    }

    @Transactional(readOnly = true)
    public MeView forIdentity(UserIdentity identity) {
        if (identity.employeeId == null) {
            return new MeView(identity.id, identity.role, identity.displayName, null, null);
        }
        Employee e = employees.findById(identity.employeeId).orElseThrow(() -> new NotFoundException("Unknown user."));
        return new MeView(identity.id, identity.role, e.fullName, e.id, e.employeeNo);
    }
}
