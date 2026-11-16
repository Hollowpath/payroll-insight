package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.leave.HolidayReplacementRules.Origin;
import com.portfolio.hrpayroll.leave.HolidayReplacementRules.Replacement;
import com.portfolio.hrpayroll.leave.LeaveViews.HolidayView;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Company holiday calendar (Admin only), typed under D-60 and with D-61 statutory replacements.
 *
 * <p>Policy for edits against existing requests (not settled by the specifications, so deliberately conservative):
 * counted days are fixed on each request at submission and are never recomputed. A holiday add, move or removal on a
 * Monday-Friday date that falls inside any PENDING or APPROVED leave request is therefore REFUSED, naming the number
 * of requests, rather than silently changing counted days or reservations. Rejected/cancelled requests are ignored.
 * Name-only edits and weekend dates are always allowed. Only a change to the set of holiday <em>dates</em> can change
 * counting, so a second holiday on a date that already is a holiday is not checked again.
 *
 * <p>Typing: a manually entered holiday must state a type (never UNCLASSIFIED, never STATUTORY_SUBSTITUTE); a
 * MANDATORY one also states its category. Legacy rows are UNCLASSIFIED until the Admin classifies them, only while the
 * year is Draft. STATUTORY_SUBSTITUTE rows are derived by {@link HolidayReplacementRules} and reconciled here under the
 * exclusive calendar lock while the year is Draft; they cannot be added, edited, classified or removed by hand. Every
 * derived change goes through the same conflict, overtime and payroll-month checks as a manual one.
 */
@Service
public class HolidayService {
    /** Shared by leave submission, exclusive here: a calendar edit and a submission can never interleave. */
    public static final long CALENDAR_LOCK_KEY = 7_201_100_001L;

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final PayrollMonthGuard monthGuard;
    private final CalendarYearService calendarYears;
    private final Clock clock;
    private final HolidayImpactService impact;
    private final SubstituteHolidayService substitutes;

    public HolidayService(JdbcClient jdbc, AuditService audit, PayrollMonthGuard monthGuard,
                          CalendarYearService calendarYears, Clock clock, HolidayImpactService impact,
                          SubstituteHolidayService substitutes) {
        this.impact = impact;
        this.substitutes = substitutes;
        this.jdbc = jdbc;
        this.calendarYears = calendarYears;
        this.audit = audit;
        this.monthGuard = monthGuard;
        this.clock = clock;
    }

    private static final String SELECT = "select id, holiday_date, name, version, holiday_type, mandatory_kind, "
            + "replaces_holiday_id, replacement_reason from holiday ";

    private static HolidayView map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        String kind = rs.getString(6);
        return new HolidayView(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class), rs.getString(3),
                rs.getLong(4), HolidayType.valueOf(rs.getString(5)), kind == null ? null : MandatoryKind.valueOf(kind),
                rs.getObject(7, UUID.class), rs.getString(8));
    }

    @Transactional(readOnly = true)
    public List<HolidayView> list(Integer year) {
        String sql = SELECT + (year != null ? "where extract(year from holiday_date) = :y " : "")
                + "order by holiday_date, name, id";
        var q = jdbc.sql(sql);
        if (year != null) q = q.param("y", year);
        return q.query(HolidayService::map).list();
    }

    @Transactional
    public HolidayView create(LocalDate date, String name, HolidayType type, MandatoryKind kind, Actor actor) {
        validate(date, name);
        validateNewType(type, kind);
        lockCalendar();
        List<Replacement> before = expectedReplacements(null);
        assertYearsDraft(Set.of(date.getYear()));
        String trimmed = name.trim();
        if (existsNamed(date, trimmed, null)) {
            throw new ConflictException("A holiday named \"" + trimmed + "\" is already set for " + date + ".",
                    Map.of("name", "Already a holiday with this name on this date."));
        }
        if (!isHolidayDate(date)) {
            assertDatesMayChange(Set.of(date), true);
        }
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.sql("insert into holiday (id, holiday_date, name, holiday_type, mandatory_kind, version, created_at, "
                            + "updated_at) values (:id, :d, :n, :type, :kind, 0, :t, :t)")
                    .param("id", id).param("d", date).param("n", trimmed).param("type", type.name())
                    .param("kind", kind == null ? null : kind.name(), java.sql.Types.VARCHAR).param("t", now).update();
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("A holiday named \"" + trimmed + "\" is already set for " + date + ".",
                    Map.of("name", "Already a holiday with this name on this date."));
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("date", date.toString());
        summary.put("name", trimmed);
        summary.put("type", type.name());
        if (kind != null) summary.put("mandatoryKind", kind.name());
        audit.record(actor, "HOLIDAY_ADDED", "HOLIDAY", id, summary);
        reconcile(before, null, actor, Mode.ORDINARY);
        return load(id);
    }

    @Transactional
    public HolidayView update(UUID id, LocalDate date, String name, Long expectedVersion, HolidayType type,
                              MandatoryKind kind, Actor actor) {
        validate(date, name);
        lockCalendar();
        HolidayView current = lockHoliday(id);
        assertNotDerived(current);
        List<Replacement> before = expectedReplacements(null);
        if (expectedVersion != null && expectedVersion != current.version()) {
            throw new ConflictException("The holiday was changed by someone else. Reload and try again.");
        }
        String trimmed = name.trim();
        // A type is only changed when one is sent; an omitted type keeps the stored one (including UNCLASSIFIED).
        HolidayType newType = type == null ? current.type() : type;
        MandatoryKind newKind = type == null ? current.mandatoryKind() : kind;
        boolean typeChanged = type != null && (newType != current.type() || newKind != current.mandatoryKind());
        if (typeChanged) {
            validateNewType(newType, newKind);
            assertYearsDraft(Set.of(current.date().getYear()));
        }
        boolean moved = !date.equals(current.date());
        Set<Integer> years = new TreeSet<>(Set.of(current.date().getYear()));
        if (moved) {
            // Changing the date needs every year it touches to be Draft; a name-only correction does not (D-46).
            years.add(date.getYear());
            assertYearsDraft(years);
            if (existsNamed(date, trimmed, id)) {
                throw new ConflictException("A holiday named \"" + trimmed + "\" is already set for " + date + ".",
                        Map.of("name", "Already a holiday with this name on this date."));
            }
            Set<LocalDate> added = isHolidayDate(date) ? Set.of() : Set.of(date);
            Set<LocalDate> removed = otherHolidayOn(current.date(), id) ? Set.of() : Set.of(current.date());
            assertDatesMayChange(removed, false);
            assertDatesMayChange(added, true);
        } else if (!trimmed.equals(current.name()) && existsNamed(date, trimmed, id)) {
            throw new ConflictException("A holiday named \"" + trimmed + "\" is already set for " + date + ".",
                    Map.of("name", "Already a holiday with this name on this date."));
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.sql("update holiday set holiday_date = :d, name = :n, holiday_type = :type, mandatory_kind = :kind, "
                            + "version = version + 1, updated_at = :t where id = :id")
                    .param("d", date).param("n", trimmed).param("type", newType.name())
                    .param("kind", newKind == null ? null : newKind.name(), java.sql.Types.VARCHAR).param("t", now)
                    .param("id", id).update();
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("A holiday named \"" + trimmed + "\" is already set for " + date + ".",
                    Map.of("name", "Already a holiday with this name on this date."));
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("previousDate", current.date().toString());
        summary.put("previousName", current.name());
        summary.put("date", date.toString());
        summary.put("name", trimmed);
        summary.put("type", newType.name());
        summary.put("previousType", current.type().name());
        audit.record(actor, "HOLIDAY_CHANGED", "HOLIDAY", id, summary);
        // Also carries a rename to the replacement days' labels (a label is not a date, so any year status allows it).
        reconcile(before, null, actor, Mode.ORDINARY);
        if (typeChanged) {
            substitutes.reconcileApprovedAnnualLeave(date.getYear(), actor);
        }
        return load(id);
    }

    /** Classifies a legacy UNCLASSIFIED row, only while its year is Draft (audited). */
    @Transactional
    public HolidayView classify(UUID id, HolidayType type, MandatoryKind kind, Long expectedVersion, Actor actor) {
        lockCalendar();
        HolidayView current = lockHoliday(id);
        assertNotDerived(current);
        List<Replacement> before = expectedReplacements(null);
        if (type == null) {
            throw new ValidationFailedException("type", "Choose a holiday type.");
        }
        validateNewType(type, kind);
        if (expectedVersion != null && expectedVersion != current.version()) {
            throw new ConflictException("The holiday was changed by someone else. Reload and try again.");
        }
        if (current.type() != HolidayType.UNCLASSIFIED) {
            throw new ConflictException("This holiday is already classified as " + current.type().name() + ". Edit it "
                    + "instead.");
        }
        assertYearsDraft(Set.of(current.date().getYear()));
        monthGuard.assertMonthsOpen(Set.of(YearMonth.from(current.date())), PayrollMonthGuard.Change.HOLIDAY_CLASSIFY);
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.sql("update holiday set holiday_type = :type, mandatory_kind = :kind, version = version + 1, "
                        + "updated_at = :t where id = :id")
                .param("type", type.name()).param("kind", kind == null ? null : kind.name(), java.sql.Types.VARCHAR)
                .param("t", now).param("id", id).update();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("date", current.date().toString());
        summary.put("name", current.name());
        summary.put("type", type.name());
        if (kind != null) summary.put("mandatoryKind", kind.name());
        audit.record(actor, "HOLIDAY_CLASSIFIED", "HOLIDAY", id, summary);
        reconcile(before, null, actor, Mode.ORDINARY);
        // Legacy approved leave never had entitlements (V8 back-fills nothing): create the ones this typing now makes due.
        substitutes.reconcileApprovedAnnualLeave(current.date().getYear(), actor);
        return load(id);
    }

    @Transactional
    public void delete(UUID id, Long expectedVersion, Actor actor) {
        lockCalendar();
        HolidayView current = lockHoliday(id);
        assertNotDerived(current);
        if (expectedVersion != null && expectedVersion != current.version()) {
            throw new ConflictException("The holiday was changed by someone else. Reload and try again.");
        }
        assertYearsDraft(Set.of(current.date().getYear()));
        List<Replacement> before = expectedReplacements(null);
        if (substitutes.isReferencedByEntitlement(id)) {
            throw new ConflictException("An approved annual-leave request holds a substitute-holiday entitlement from this "
                    + "holiday, so it cannot be deleted. No change was made.");
        }
        if (!otherHolidayOn(current.date(), id)) {
            assertDatesMayChange(Set.of(current.date()), false);
        }
        // Its derived replacements (they reference it, possibly in the next year) go first, through the same checks.
        reconcile(before, id, actor, Mode.ORDINARY);
        jdbc.sql("delete from holiday where id = :id").param("id", id).update();
        audit.record(actor, "HOLIDAY_REMOVED", "HOLIDAY", id,
                Map.of("date", current.date().toString(), "name", current.name()));
    }

    // ---- mid-year binding holidays and optional-event adoption (D-63, D-64, D-69) ------------------------

    public record BindingResult(HolidayView holiday, int leaveRecounted, int entitlementsCreated, int overtimeInvalidated,
                                int substitutesDisplaced) {}

    /**
     * Records a binding additional Federal holiday (D-63: always recordable, so a Complete year does not block it). The
     * affected leave is recounted, missing substitute entitlements are created and conflicting overtime is invalidated,
     * all in one transaction.
     */
    @Transactional
    public BindingResult recordBindingFederal(LocalDate date, String name, Boolean confirmed, Actor actor) {
        return midYear(date, name, confirmed, actor, HolidayType.ADDITIONAL_FEDERAL, Mode.BINDING_FEDERAL);
    }

    /**
     * Adopts an optional State event as an additional company-paid holiday (D-69): the year must have been reopened
     * (Draft), the Admin must confirm explicitly, and the row records who adopted it and when.
     */
    @Transactional
    public BindingResult adoptOptional(LocalDate date, String name, Boolean confirmed, Actor actor) {
        return midYear(date, name, confirmed, actor, HolidayType.OPTIONAL_COMPANY_PAID, Mode.ADOPTION);
    }

    private BindingResult midYear(LocalDate date, String name, Boolean confirmed, Actor actor, HolidayType type, Mode mode) {
        validate(date, name);
        if (!Boolean.TRUE.equals(confirmed)) {
            throw new ValidationFailedException("confirmed", mode == Mode.ADOPTION
                    ? "Confirm that this optional event is adopted as a company-paid holiday and that affected leave will be "
                    + "recounted and conflicting overtime invalidated."
                    : "Confirm that this binding holiday is recorded and that affected leave will be recounted and "
                    + "conflicting overtime invalidated.");
        }
        lockCalendar();
        List<Replacement> before = expectedReplacements(null);
        if (mode == Mode.ADOPTION) {
            assertYearsDraft(Set.of(date.getYear()));
        }
        String trimmed = name.trim();
        if (existsNamed(date, trimmed, null)) {
            throw new ConflictException("A holiday named \"" + trimmed + "\" is already set for " + date + ".",
                    Map.of("name", "Already a holiday with this name on this date."));
        }
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        boolean adoption = mode == Mode.ADOPTION;
        jdbc.sql("insert into holiday (id, holiday_date, name, holiday_type, adopted_at, adopted_by, version, created_at, "
                        + "updated_at) values (:id, :d, :n, :type, :aat, :aby, 0, :t, :t)")
                .param("id", id).param("d", date).param("n", trimmed).param("type", type.name())
                .param("aat", adoption ? now : null, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("aby", adoption ? actor.userId() : null, java.sql.Types.OTHER).param("t", now).update();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("date", date.toString());
        summary.put("name", trimmed);
        summary.put("type", type.name());
        summary.put("path", adoption ? "OPTIONAL_ADOPTION" : "BINDING_FEDERAL");
        audit.record(actor, adoption ? "HOLIDAY_OPTIONAL_ADOPTED" : "HOLIDAY_BINDING_ADDED", "HOLIDAY", id, summary);
        // The date itself is always considered: even when a legacy (unclassified) row already made it a non-working day, the
        // new typed row makes it a paid holiday, so missing substitute entitlements are created (recount and invalidation
        // are no-ops for a date that already was a holiday).
        Reconciled reconciled = reconcileDates(before, null, actor, mode);
        Set<LocalDate> newDates = new LinkedHashSet<>(reconciled.becameHolidays());
        newDates.add(date);
        HolidayImpactService.Impact result = impact.apply(newDates, reconciled.vacatedByMoves(), trimmed, actor,
                adoption ? PayrollMonthGuard.Change.ADOPT_OPTIONAL_HOLIDAY : PayrollMonthGuard.Change.BINDING_HOLIDAY);
        return new BindingResult(load(id), result.leaveRecounted(), result.entitlementsCreated(),
                result.overtimeInvalidated(), result.substitutesDisplaced());
    }

    // ---- derived replacements (D-61) -----------------------------------------------------------------------

    /** The earliest and latest calendar year the application supports (a replacement may not fall outside it). */
    private static final int FIRST_YEAR = 2000, LAST_YEAR = 2100;

    private record Stored(UUID id, UUID originId, LocalDate date, String reason, String name, LocalDate originDate,
                          String originName) {}

    /** Every non-derived paid holiday of every year: D-61 works on one continuous calendar, not on isolated years. */
    private List<Origin> loadOrigins(UUID exclude) {
        return jdbc.sql("select id, holiday_date, name, holiday_type from holiday where holiday_type in ('MANDATORY',"
                        + "'SELECTED_SIX','ADDITIONAL_FEDERAL','OPTIONAL_COMPANY_PAID') order by holiday_date, id")
                .query((rs, n) -> new Origin(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class),
                        rs.getString(3), HolidayType.valueOf(rs.getString(4))))
                .list().stream().filter(o -> !o.id().equals(exclude)).toList();
    }

    /** The replacements the rules require for the whole calendar as it stands now. The calendar lock is held. */
    private List<Replacement> expectedReplacements(UUID excludeOrigin) {
        return HolidayReplacementRules.derive(loadOrigins(excludeOrigin));
    }

    private static String key(Replacement r) {
        return key(r.originId(), r.date(), r.reason().name());
    }

    /**
     * Brings the derived STATUTORY_SUBSTITUTE rows in line with the rules for the whole calendar after one edit. The
     * calendar lock is held and the whole edit is one transaction, so any refusal here undoes the origin edit too.
     *
     * <p>{@code before} is what the rules required before the edit; the difference to the requirement after it is what
     * the edit causes. A required change whose origin year or landing year is Complete refuses the entire edit (a
     * Complete calendar is never altered, even by an edit in the adjacent Draft year). A replacement that would land
     * outside the supported years is refused. A mismatch not caused by this edit (for example a legacy year that never
     * had its replacements) is repaired only where every year involved is Draft and is otherwise left alone.
     */
    private void reconcile(List<Replacement> before, UUID excludeOrigin, Actor actor, Mode mode) {
        reconcileDates(before, excludeOrigin, actor, mode);
    }

    /** How derived-row changes are checked: the ordinary calendar edit, or one of the two explicit mid-year paths. */
    private enum Mode { ORDINARY, BINDING_FEDERAL, ADOPTION }

    /** What a mid-year reconciliation changed: dates that became holidays and dates a replacement moved away from. */
    private record Reconciled(Set<LocalDate> becameHolidays, Set<LocalDate> vacatedByMoves) {}

    private record Move(Stored from, Replacement to) {}

    /**
     * Matches stored derived rows to the newly required replacements BY ORIGIN. A row whose origin still needs a
     * replacement keeps its identity and is moved in place (date, reason, label, version), so an entitlement that references
     * it stays valid; only a replacement that ceases to exist is removed (and is refused while an entitlement references it).
     */
    private Reconciled reconcileDates(List<Replacement> before, UUID excludeOrigin, Actor actor, Mode mode) {
        List<Origin> origins = loadOrigins(excludeOrigin);
        Map<UUID, Origin> originById = origins.stream().collect(Collectors.toMap(Origin::id, o -> o));
        List<Replacement> after = HolidayReplacementRules.derive(origins);
        Map<UUID, Replacement> afterByOrigin = new LinkedHashMap<>();
        after.forEach(r -> afterByOrigin.put(r.originId(), r));
        Set<String> beforeKeys = before.stream().map(HolidayService::key).collect(Collectors.toSet());
        List<Stored> stored = jdbc.sql("select d.id, d.replaces_holiday_id, d.holiday_date, d.replacement_reason, d.name, "
                        + "o.holiday_date, o.name from holiday d join holiday o on o.id = d.replaces_holiday_id "
                        + "where d.holiday_type = 'STATUTORY_SUBSTITUTE' order by d.id")
                .query((rs, n) -> new Stored(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, LocalDate.class), rs.getString(4), rs.getString(5),
                        rs.getObject(6, LocalDate.class), rs.getString(7)))
                .list();
        Set<UUID> storedOrigins = stored.stream().map(Stored::originId).collect(Collectors.toSet());

        List<Stored> removals = new ArrayList<>();
        List<Move> moves = new ArrayList<>();
        List<Replacement> additions = new ArrayList<>();
        for (Stored s : stored) {
            String k = key(s.originId(), s.date(), s.reason());
            Replacement r = afterByOrigin.get(s.originId());
            if (r != null && key(r).equals(k)) continue;
            int originYear = s.originDate().getYear();
            if (r != null) {
                assertSupportedYear(r.date());
                boolean caused = beforeKeys.contains(k) && !beforeKeys.contains(key(r));
                if (caused || allDraft(originYear, s.date().getYear(), r.date().getYear())) {
                    requireChangeAllowed("move", s.date(), originYear, s.date().getYear(), mode);
                    requireChangeAllowed("move", r.date(), originYear, r.date().getYear(), mode);
                    if (mode == Mode.ORDINARY && substitutes.isReferencedByEntitlement(s.id())) {
                        throw new ConflictException("The statutory replacement day on " + s.date() + " holds a "
                                + "substitute-holiday entitlement and cannot move by an ordinary calendar edit. No change "
                                + "was made.");
                    }
                    moves.add(new Move(s, r));
                }
                continue;
            }
            boolean forced = s.originId().equals(excludeOrigin);
            if (forced || beforeKeys.contains(k) || allDraft(originYear, s.date().getYear())) {
                requireChangeAllowed("remove", s.date(), originYear, s.date().getYear(), mode);
                if (substitutes.isReferencedByEntitlement(s.id())) {
                    throw new ConflictException("The statutory replacement day on " + s.date() + " holds a substitute-holiday "
                            + "entitlement and cannot be removed. No change was made.");
                }
                removals.add(s);
            }
        }
        for (Replacement r : after) {
            if (storedOrigins.contains(r.originId())) continue;
            int originYear = originById.get(r.originId()).date().getYear();
            assertSupportedYear(r.date());
            if (!beforeKeys.contains(key(r)) || allDraft(originYear, r.date().getYear())) {
                requireChangeAllowed("add", r.date(), originYear, r.date().getYear(), mode);
                additions.add(r);
            }
        }

        Set<LocalDate> touched = new LinkedHashSet<>();
        removals.forEach(s -> touched.add(s.date()));
        additions.forEach(r -> touched.add(r.date()));
        moves.forEach(m -> {
            touched.add(m.from().date());
            touched.add(m.to().date());
        });
        Map<LocalDate, Boolean> existedBefore = new LinkedHashMap<>();
        touched.forEach(d -> existedBefore.put(d, isHolidayDate(d)));

        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        for (Stored s : removals) {
            jdbc.sql("delete from holiday where id = :id").param("id", s.id()).update();
            audit.record(actor, "HOLIDAY_REPLACEMENT_REMOVED", "HOLIDAY", s.id(), Map.of("date", s.date().toString()));
        }
        Set<UUID> movedIds = new LinkedHashSet<>();
        for (Move m : moves) {
            String label = replacementName(originById.get(m.from().originId()).name());
            jdbc.sql("update holiday set holiday_date = :d, replacement_reason = :r, name = :n, version = version + 1, "
                            + "updated_at = :t where id = :id")
                    .param("d", m.to().date()).param("r", m.to().reason().name()).param("n", label).param("t", now)
                    .param("id", m.from().id()).update();
            movedIds.add(m.from().id());
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("from", m.from().date().toString());
            summary.put("to", m.to().date().toString());
            summary.put("reason", m.to().reason().name());
            summary.put("replaces", m.from().originId().toString());
            audit.record(actor, "HOLIDAY_REPLACEMENT_MOVED", "HOLIDAY", m.from().id(), summary);
        }
        for (Replacement r : additions) {
            addDerived(r, originById.get(r.originId()).name(), actor);
        }
        Set<LocalDate> becameHolidays = new LinkedHashSet<>();
        Set<LocalDate> vacated = new LinkedHashSet<>();
        moves.forEach(m -> vacated.add(m.from().date()));
        for (LocalDate d : touched) {
            boolean nowHoliday = isHolidayDate(d);
            if (existedBefore.get(d) != nowHoliday) {
                if (mode == Mode.ORDINARY) {
                    assertDatesMayChange(Set.of(d), nowHoliday);
                } else if (nowHoliday) {
                    becameHolidays.add(d);   // leave recount and overtime invalidation happen in the mid-year path
                } else {
                    throw new ConflictException("This change would stop " + d + " being a holiday, which a binding holiday "
                            + "never does. No change was made.");
                }
            }
        }
        // A rename follows to the replacement days' labels. A label is not a date, so it is allowed in any year status.
        for (Stored s : stored) {
            Origin o = originById.get(s.originId());
            if (o != null && !removals.contains(s) && !movedIds.contains(s.id())
                    && !s.name().equals(replacementName(o.name()))) {
                jdbc.sql("update holiday set name = :n, version = version + 1, updated_at = :t where id = :id")
                        .param("n", replacementName(o.name())).param("t", now).param("id", s.id()).update();
            }
        }
        return new Reconciled(becameHolidays, vacated);
    }

    private static void assertSupportedYear(LocalDate date) {
        if (date.getYear() > LAST_YEAR || date.getYear() < FIRST_YEAR) {
            throw new ConflictException("This change would need a statutory replacement day on " + date
                    + ", outside the supported calendar years " + FIRST_YEAR + "-" + LAST_YEAR + ". No change was made.");
        }
    }

    private boolean allDraft(int... years) {
        for (int y : years) {
            if ("COMPLETE".equals(calendarYears.statusOf(y))) return false;
        }
        return true;
    }

    /** A derived row's origin year and landing year are both affected calendars; neither may be Complete. */
    private void requireChangeAllowed(String what, LocalDate date, int originYear, int landingYear, Mode mode) {
        if (mode == Mode.BINDING_FEDERAL) {
            return;   // a binding Federal holiday must always be recordable (D-63), even beside a Complete year
        }
        for (int y : new TreeSet<>(List.of(originYear, landingYear))) {
            if ("COMPLETE".equals(calendarYears.statusOf(y))) {
                throw new ConflictException("This change would " + what + " the statutory replacement day on " + date
                        + ", which belongs to the Complete " + y + " calendar. Reopen " + y + " first. No change was "
                        + "made.", Map.of("date", "The " + y + " calendar is Complete."));
            }
        }
    }

    private static String replacementName(String originName) {
        return (originName.length() > 80 ? originName.substring(0, 80) : originName) + " (replacement)";
    }

    private static String key(UUID origin, LocalDate date, String reason) {
        return origin + "|" + date + "|" + reason;
    }

    private void addDerived(Replacement r, String originName, Actor actor) {
        LocalDate date = r.date();
        String name = replacementName(originName);
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.sql("insert into holiday (id, holiday_date, name, holiday_type, replaces_holiday_id, "
                            + "replacement_reason, version, created_at, updated_at) values (:id, :d, :n, "
                            + "'STATUTORY_SUBSTITUTE', :o, :r, 0, :t, :t)")
                    .param("id", id).param("d", date).param("n", name).param("o", r.originId())
                    .param("r", r.reason().name()).param("t", now).update();
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("The statutory replacement for " + originName + " on " + date
                    + " conflicts with an existing holiday. No change was made.");
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("date", date.toString());
        summary.put("name", name);
        summary.put("replaces", r.originId().toString());
        summary.put("reason", r.reason().name());
        audit.record(actor, "HOLIDAY_REPLACEMENT_ADDED", "HOLIDAY", id, summary);
    }

    // ---- checks --------------------------------------------------------------------------------------------

    private static void assertNotDerived(HolidayView h) {
        if (h.type() == HolidayType.STATUTORY_SUBSTITUTE) {
            throw new ConflictException("This is a statutory replacement day derived automatically from the holiday it "
                    + "replaces. Change that holiday instead.");
        }
    }

    private static void validateNewType(HolidayType type, MandatoryKind kind) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (type == null) {
            errors.put("type", "Choose a holiday type.");
        } else if (!type.isManuallySelectable()) {
            errors.put("type", type == HolidayType.UNCLASSIFIED
                    ? "A new holiday cannot be unclassified. Choose a type."
                    : "Statutory replacement days are derived automatically and cannot be chosen.");
        } else if (type == HolidayType.MANDATORY && kind == null) {
            errors.put("mandatoryKind", "Choose which mandatory holiday this is.");
        } else if (type != HolidayType.MANDATORY && kind != null) {
            errors.put("mandatoryKind", "Only a mandatory holiday has a mandatory category.");
        }
        if (!errors.isEmpty()) throw new ValidationFailedException(errors);
    }

    /** Adding, deleting or moving a holiday needs every affected year to be Draft (D-46); the calendar lock is held. */
    private void assertYearsDraft(Set<Integer> years) {
        for (int year : new TreeSet<>(years)) {
            if ("COMPLETE".equals(calendarYears.statusOf(year))) {
                throw new ConflictException("The " + year + " holiday calendar is Complete, so a holiday cannot be added, "
                        + "deleted or moved in it. Ask the Admin to Reopen the year first. Renaming a holiday is still "
                        + "allowed. No change was made.", Map.of("date", "The " + year + " calendar is Complete."));
            }
        }
    }

    /**
     * A change to the set of holiday dates must not touch pending or approved leave or overtime (D-28, D-45), and the
     * payroll month must be open. {@code adding} also guards overtime: a date holding live overtime cannot become a holiday.
     */
    private void assertDatesMayChange(Set<LocalDate> dates, boolean adding) {
        if (dates.isEmpty()) return;
        assertNoLiveRequestsOn(dates);
        if (adding) {
            for (LocalDate d : dates) assertNoLiveOvertimeOn(d);
        }
        monthGuard.assertMonthsOpen(dates.stream().map(YearMonth::from).collect(Collectors.toSet()),
                PayrollMonthGuard.Change.CALENDAR_EDIT);
    }

    /**
     * A date holding pending or approved overtime cannot become a holiday (D-45). Overtime is never changed or rejected
     * automatically, so the edit is refused instead. Rejected entries are history and never block.
     */
    private void assertNoLiveOvertimeOn(LocalDate date) {
        int n = jdbc.sql("select count(*) from overtime_entry where work_date = :d and status in ('PENDING','APPROVED')")
                .param("d", date).query(Integer.class).single();
        if (n > 0) {
            throw new ConflictException("The calendar cannot change for " + date + ": " + n + " pending or approved "
                    + "overtime entr" + (n == 1 ? "y" : "ies") + " already fall on it. Overtime is never changed or "
                    + "rejected automatically. No change was made.",
                    Map.of("date", n + " existing overtime entr" + (n == 1 ? "y" : "ies") + " on this date."));
        }
    }

    private void validate(LocalDate date, String name) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (date == null || date.getYear() < 2000 || date.getYear() > 2100) errors.put("date", "Enter a date between 2000 and 2100.");
        if (name == null || name.isBlank()) errors.put("name", "A name is required.");
        if (!errors.isEmpty()) throw new ValidationFailedException(errors);
    }

    private void lockCalendar() {
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock(:k)) s").param("k", CALENDAR_LOCK_KEY)
                .query(Long.class).single();
    }

    private boolean existsNamed(LocalDate date, String name, UUID exceptId) {
        return jdbc.sql("select count(*) from holiday where holiday_date = :d and name = :n "
                        + "and (cast(:x as uuid) is null or id <> :x)")
                .param("d", date).param("n", name).param("x", exceptId, java.sql.Types.OTHER)
                .query(Integer.class).single() > 0;
    }

    private boolean isHolidayDate(LocalDate date) {
        return jdbc.sql("select count(*) from holiday where holiday_date = :d").param("d", date)
                .query(Integer.class).single() > 0;
    }

    private boolean otherHolidayOn(LocalDate date, UUID exceptId) {
        return jdbc.sql("select count(*) from holiday where holiday_date = :d and id <> :x").param("d", date)
                .param("x", exceptId).query(Integer.class).single() > 0;
    }

    private HolidayView load(UUID id) {
        return jdbc.sql(SELECT + "where id = :id").param("id", id).query(HolidayService::map).single();
    }

    private HolidayView lockHoliday(UUID id) {
        return jdbc.sql(SELECT + "where id = :id for update").param("id", id).query(HolidayService::map).optional()
                .orElseThrow(() -> new NotFoundException("Holiday not found."));
    }

    private void assertNoLiveRequestsOn(Set<LocalDate> dates) {
        for (LocalDate d : new LinkedHashSet<>(dates)) {
            if (!LeaveCalendar.isWeekday(d)) continue; // weekends are never counted, so nothing can change
            int n = jdbc.sql("select count(*) from leave_request where status in ('PENDING','APPROVED') "
                            + "and start_date <= :d and end_date >= :d")
                    .param("d", d).query(Integer.class).single();
            if (n > 0) {
                throw new ConflictException("The calendar cannot change for " + d + ": " + n + " pending or approved leave "
                        + "request(s) already cover it, and their counted days are fixed at submission. "
                        + "No change was made.", Map.of("date", n + " existing request(s) cover this date."));
            }
        }
    }
}
