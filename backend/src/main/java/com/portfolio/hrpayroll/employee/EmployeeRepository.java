package com.portfolio.hrpayroll.employee;

import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.Lock;

public interface EmployeeRepository extends JpaRepository<Employee, UUID> {

    /** Row lock that serializes employment-date edits with leave submissions (which lock the same row). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from Employee e where e.id = :id")
    Optional<Employee> findForUpdate(@Param("id") UUID id);

    @Query(value = "select nextval('employee_no_seq')", nativeQuery = true)
    long nextEmployeeSequence();

    /** Name / employee-number search only. Callers pass an already lower-cased, escaped pattern. */
    @Query("select e from Employee e where lower(e.fullName) like :pattern escape '\\' "
            + "or lower(e.employeeNo) like :pattern escape '\\'")
    Page<Employee> search(@Param("pattern") String pattern, Pageable pageable);
}
