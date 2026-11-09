package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.identity.PasswordGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;

/** Exactly one Admin and one Payroll Officer: enforced by database unique indexes, including under concurrency. */
class SingleAdminOfficerIT extends IntegrationTestBase {

    @Test
    void secondOfficerIsRejectedSequentially() throws Exception {
        Accounts acc = seedAccounts();
        String auth = bearer(login(acc.adminEmail(), acc.adminPassword()));
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(validCreateBody("Second Officer", "000000121212",
                                "second.officer@example.invalid", "PAYROLL_OFFICER"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errors.role").exists());
        assertThat(count("SELECT count(*) FROM user_identity WHERE role = 'PAYROLL_OFFICER'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM employee")).isEqualTo(3);
    }

    @Test
    void adminCannotBeCreatedThroughTheApi() throws Exception {
        Accounts acc = seedAccounts();
        String auth = bearer(login(acc.adminEmail(), acc.adminPassword()));
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(validCreateBody("Second Admin", "000000131313",
                                "second.admin@example.invalid", "ADMIN"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.role").exists());
    }

    @Test
    void databaseRejectsASecondActiveAdminOrOfficerEvenWithoutTheApplicationCheck() throws Exception {
        seedAccounts();
        org.junit.jupiter.api.Assertions.assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "INSERT INTO user_identity (id, email, password_hash, role, employee_id, display_name, active, created_at) "
                        + "VALUES (gen_random_uuid(), 'x@example.invalid', 'h', 'ADMIN', NULL, 'Second', true, now())"));
        String employeeId = jdbc.queryForObject("SELECT id::text FROM employee WHERE employee_no = 'EMP-0003'", String.class);
        org.junit.jupiter.api.Assertions.assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "INSERT INTO user_identity (id, email, password_hash, role, employee_id, active, created_at) "
                        + "VALUES (gen_random_uuid(), 'y@example.invalid', 'h', 'PAYROLL_OFFICER', ?::uuid, true, now())",
                employeeId));
        // An inactive duplicate is allowed (history), but an Admin must never be linked to an employee record.
        org.junit.jupiter.api.Assertions.assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "INSERT INTO user_identity (id, email, password_hash, role, employee_id, display_name, active, created_at) "
                        + "VALUES (gen_random_uuid(), 'z@example.invalid', 'h', 'ADMIN', ?::uuid, 'Linked', false, now())",
                employeeId));
    }

    @Test
    void concurrentOfficerCreationYieldsExactlyOneSuccess() throws Exception {
        for (int round = 0; round < 6; round++) {
            resetDatabase();
            String adminPassword = PasswordGenerator.generate();
            identityService.createAdmin("admin@example.invalid", "Test Admin", adminPassword, TEST_ACTOR);
            String auth = bearer(login("admin@example.invalid", adminPassword));

            ExecutorService pool = Executors.newFixedThreadPool(2);
            CyclicBarrier barrier = new CyclicBarrier(2);
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                String id = "00000099" + round + i + "00".substring(0, 2);
                String body = json.writeValueAsString(validCreateBody("Concurrent Officer " + i, id.substring(0, 12),
                        "concurrent" + round + i + "@example.invalid", "PAYROLL_OFFICER"));
                tasks.add(() -> {
                    barrier.await();
                    return mvc.perform(post("/api/employees").header("Authorization", auth)
                                    .contentType(MediaType.APPLICATION_JSON).content(body))
                            .andReturn().getResponse().getStatus();
                });
            }
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : pool.invokeAll(tasks)) {
                statuses.add(f.get());
            }
            pool.shutdown();

            assertThat(statuses).as("round %d statuses", round).containsExactlyInAnyOrder(201, 409);
            assertThat(count("SELECT count(*) FROM user_identity WHERE role = 'PAYROLL_OFFICER'")).isEqualTo(1);
            // the losing request rolled back completely: no orphan employee, salary or audit rows
            assertThat(count("SELECT count(*) FROM employee")).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM salary_version")).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'EMPLOYEE_CREATED'")).isEqualTo(1);
        }
    }

    @Test
    void concurrentAdminCreationYieldsExactlyOneSuccess() throws Exception {
        for (int round = 0; round < 6; round++) {
            resetDatabase();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CyclicBarrier barrier = new CyclicBarrier(2);
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                String email = "admin" + i + "@example.invalid";
                tasks.add(() -> {
                    barrier.await();
                    try {
                        identityService.createAdmin(email, "Admin", PasswordGenerator.generate(), TEST_ACTOR);
                        return true;
                    } catch (ConflictException e) {
                        return false;
                    }
                });
            }
            int successes = 0;
            for (Future<Boolean> f : pool.invokeAll(tasks)) {
                if (f.get()) successes++;
            }
            pool.shutdown();
            assertThat(successes).as("round %d", round).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM user_identity WHERE role = 'ADMIN'")).isEqualTo(1);
        }
    }

    private long count(String sql) {
        return jdbc.queryForObject(sql, Long.class);
    }
}
