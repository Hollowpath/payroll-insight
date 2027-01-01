package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The rehearsal of docs/deployment-verification-2026-12-20.md, reproduced by the real engine, and the review's answers to it. */
class PayrollReviewRehearsalIT extends PayrollReviewTestBase {

    @Test
    void theRealWorkflowReproducesTheRehearsalAndTheReviewReconcilesIt() throws Exception {
        rehearsal();
        JsonNode a = ask("2026-02", "Why did net payroll increase compared with the previous month?");
        assertThat(a.get("status").asText()).isEqualTo("ANSWERED");
        assertThat(a.get("mode").asText()).isEqualTo("OFFLINE");
        assertThat(a.get("modeLabel").asText()).startsWith("No AI model was used");
        assertThat(a.at("/comparison/kind").asText()).isEqualTo("PREVIOUS_PAID");
        assertThat(a.at("/comparison/base/wageMonth").asText()).isEqualTo("2026-01");
        assertThat(a.at("/comparison/base/status").asText()).isEqualTo("PAID");
        assertThat(a.at("/comparison/selected/revisionNo").asInt()).isEqualTo(1);
        assertThat(a.get("headline").asText()).contains("Company net pay rose by RM 338.43", "Test Employee A", "+RM 302.08");

        assertThat(row(a, "net").get("base").asText()).isEqualTo("6610.37");
        assertThat(row(a, "net").get("selected").asText()).isEqualTo("6948.80");
        assertThat(row(a, "net").get("change").asText()).isEqualTo("+338.43");
        assertThat(row(a, "basic").get("change").asText()).isEqualTo("+400.00");
        assertThat(row(a, "overtime").get("change").asText()).isEqualTo("-37.87");
        assertThat(row(a, "gross").get("change").asText()).isEqualTo("+362.13");
        assertThat(row(a, "totalDeductions").get("change").asText()).isEqualTo("+23.70");
        assertThat(a.at("/reconciliation/residual").asText()).isEqualTo("0.00");
        assertThat(a.at("/reconciliation/reconciles").asBoolean()).isTrue();

        JsonNode person = contributor(a, acc.employeeAId());
        assertThat(person.get("grossChange").asText()).isEqualTo("+362.13");
        assertThat(person.get("deductionChange").asText()).isEqualTo("+60.05");
        assertThat(person.get("netChange").asText()).isEqualTo("+302.08");
        JsonNode pegawai = contributor(a, acc.officerId());
        assertThat(pegawai.get("grossChange").asText()).isEqualTo("0.00");
        assertThat(pegawai.get("deductionChange").asText()).isEqualTo("-36.35");
        assertThat(pegawai.get("netChange").asText()).isEqualTo("+36.35");
        assertThat(a.get("contributors").get(0).get("employeeId").asText()).isEqualTo(acc.employeeAId().toString());

        assertThat(finding(a, "salary-EMP-0002").get("detail").asText()).contains("RM 3,500.00 → RM 3,900.00", "+400.00");
        assertThat(finding(a, "overtime-EMP-0002").get("detail").asText()).contains("90 minutes, RM 37.87", "2026-01-14", "-37.87");
        assertThat(finding(a, "deductions-EMP-0001").get("title").asText()).contains("unchanged gross");
        String pcb = finding(a, "pcb-EMP-0001").get("detail").asText();
        assertThat(pcb).contains("RM 50.00 → RM 13.65", "35000.07 → 35000", "different saved tax table row");
        assertThat(finding(a, "limits").get("basis").asText()).isEqualTo("UNAVAILABLE");
        assertThat(a.get("unavailable").toString()).contains("not why");
        assertThat(finding(a, "salary-EMP-0002").get("evidence").toString())
                .contains("/payroll/2026-02/employees/" + acc.employeeAId(), "/payroll/2026-01/employees/" + acc.employeeAId());
        assertThat(finding(a, "net-change").get("evidence").toString()).contains("/payroll/2026-02/changes/2026-01");
        System.out.println("REHEARSAL-PCB " + pcb);
        System.out.println("REHEARSAL-ANSWER " + a);
    }

    @Test
    void theFlatGrossQuestionNamesWhoAndFollowUpsKeepTheirSubject() throws Exception {
        rehearsal();
        JsonNode flat = ask("2026-02", "Why did deductions change even though gross pay stayed the same?");
        assertThat(flat.get("headline").asText()).contains("Company gross pay was not the same", "+RM 362.13",
                "unchanged gross pay for: Test Officer (-RM 36.35)");

        JsonNode top = ask("2026-02", "Who contributed most to this change?");
        assertThat(top.get("headline").asText()).startsWith("Largest contributor: Test Employee A (EMP-0002, +RM 302.08)");
        assertThat(top.at("/focus/employeeNo").asText()).isEqualTo("EMP-0002");

        JsonNode overtime = ask("2026-02", "How much of that came from overtime?", top.get("context"));
        assertThat(overtime.at("/focus/employeeNo").asText()).isEqualTo("EMP-0002");
        assertThat(overtime.get("headline").asText()).contains("Overtime pay -RM 37.87", "rose by RM 302.08");
        assertThat(ids(overtime).get(0)).isEqualTo("overtime-EMP-0002");
        assertThat(row(overtime, "net").get("change").asText()).isEqualTo("+302.08");

        JsonNode leave = ask("2026-02", "What about leave?", overtime.get("context"));
        assertThat(leave.at("/focus/employeeNo").asText()).isEqualTo("EMP-0002");
        assertThat(leave.get("headline").asText()).contains("leave did not change pay");
        assertThat(ids(leave)).contains("leave-none");

        JsonNode that = ask("2026-02", "Why did that employee's net pay change?", leave.get("context"));
        assertThat(that.get("headline").asText()).contains("Test Employee A", "rose by RM 302.08");

        JsonNode pegawai = ask("2026-02", "What about the Officer?", that.get("context"));
        assertThat(pegawai.at("/focus/employeeNo").asText()).isEqualTo("EMP-0001");
        assertThat(row(pegawai, "gross").get("change").asText()).isEqualTo("0.00");
        assertThat(row(pegawai, "net").get("change").asText()).isEqualTo("+36.35");
        assertThat(pegawai.at("/comparison/notes").toString()).contains("current account role");

        JsonNode evidence = ask("2026-02", "Show the evidence.", pegawai.get("context"));
        assertThat(ids(evidence)).contains("rows-EMP-0001", "pcb-EMP-0001");

        JsonNode named = ask("2026-02", "Did salary or overtime explain Test Employee A's change?");
        assertThat(named.get("headline").asText()).contains("Basic pay +RM 400.00", "Overtime pay -RM 37.87");
    }

    @Test
    void abbreviatedMonthNamesAreNotMistakenForPeople() throws Exception {
        rehearsal();
        JsonNode a = ask("2026-02", "Compare Jan with Feb. Who is missing from either comparison?");
        assertThat(a.get("status").asText()).isEqualTo("ANSWERED");
        assertThat(a.at("/comparison/base/wageMonth").asText()).isEqualTo("2026-01");
    }

    @Test
    void theSameInvestigationWorksInMalay() throws Exception {
        rehearsal();
        JsonNode a = ask("2026-02", "Kenapa jumlah gaji bersih meningkat berbanding bulan sebelumnya?");
        assertThat(a.get("language").asText()).isEqualTo("ms");
        assertThat(a.get("modeLabel").asText()).startsWith("Tiada model AI digunakan");
        assertThat(a.get("status").asText()).isEqualTo("ANSWERED");
        assertThat(a.get("headline").asText()).contains("Gaji bersih syarikat meningkat sebanyak RM 338.43", "Penyumbang terbesar: Test Employee A");
        JsonNode top = ask("2026-02", "Siapa yang paling banyak menyumbang kepada perubahan ini?", a.get("context"));
        assertThat(top.at("/focus/employeeNo").asText()).isEqualTo("EMP-0002");
        JsonNode ot = ask("2026-02", "Bagaimana pula dengan kerja lebih masa?", top.get("context"));
        assertThat(ot.at("/focus/employeeNo").asText()).isEqualTo("EMP-0002");
        assertThat(ot.get("headline").asText()).contains("Bayaran kerja lebih masa -RM 37.87");
        JsonNode that = ask("2026-02", "Kenapa gaji bersih pekerja itu berubah?", ot.get("context"));
        assertThat(that.get("headline").asText()).contains("Test Employee A: gaji bersih meningkat sebanyak RM 302.08");
        JsonNode pegawai = ask("2026-02", "Bagaimana pula dengan pegawai gaji?", that.get("context"));
        assertThat(pegawai.at("/focus/employeeNo").asText()).isEqualTo("EMP-0001");
        JsonNode flat = ask("2026-02", "Kenapa potongan berubah walaupun gaji kasar sama?");
        assertThat(flat.get("headline").asText()).contains("Potongan berubah walaupun gaji kasar sama bagi: Test Officer (-RM 36.35)");
        JsonNode revision = ask("2026-02", "Tunjukkan perbezaan dengan semakan sebelumnya.");
        assertThat(revision.get("status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(revision.get("headline").asText()).contains("Tiada semakan yang lebih awal");
    }

    @Test
    void everySuggestedAndFollowUpQuestionIsUnderstood() throws Exception {
        rehearsal();
        JsonNode options = options("2026-02");
        assertThat(options.at("/previousPaid/wageMonth").asText()).isEqualTo("2026-01");
        assertThat(options.get("displayedRevisionNo").asInt()).isEqualTo(1);
        JsonNode context = ask("2026-02", "Who contributed most to this change?").get("context");
        for (String lang : new String[] {"en", "ms"}) {
            for (JsonNode q : options.at("/suggestions/" + lang)) {
                String status = ask("2026-02", q.asText()).get("status").asText();
                // The revision suggestion is honestly unavailable: February has a single revision.
                assertThat(status).as(q.asText()).isIn("ANSWERED", "UNAVAILABLE");
            }
        }
        for (String q : new String[] {"What about overtime?", "What about leave?", "Why did deductions change?", "Show the evidence.",
                "Who is missing from either comparison?", "Which results are blocked or cannot be reconciled?",
                "Why did net payroll change compared with the previous month?", "Bagaimana pula dengan kerja lebih masa?",
                "Bagaimana pula dengan cuti?", "Kenapa potongan berubah?", "Tunjukkan bukti.", "Siapa yang tiada dalam mana-mana perbandingan?",
                "Keputusan mana yang disekat atau tidak boleh diselaraskan?"}) {
            assertThat(ask("2026-02", q, context).get("status").asText()).as(q).isEqualTo("ANSWERED");
        }
    }
}
