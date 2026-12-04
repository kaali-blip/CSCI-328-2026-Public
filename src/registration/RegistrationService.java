package registration;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class RegistrationService {
    private final EligibilityChecker eligibility;
    private final SchedulePlanner planner;
    private List<EligibilityReason> lastReasons = List.of();

    private final WaitlistManager waitlist = new WaitlistManager();
    private final AuditLog audit = new AuditLog();
    private final NotificationGateway notifications = new NotificationGateway();

    private record RegistrationKey(String studentId, String crn) { }
    private final Map<RegistrationKey, Registration> active = new HashMap<>();
    private final List<Registration> history = new ArrayList<>();

    public RegistrationService() {
        this(new CourseCatalog());
    }

    public RegistrationService(CourseCatalog catalog) {
        Objects.requireNonNull(catalog);
        this.eligibility = new EligibilityChecker(catalog);
        this.planner = new SchedulePlanner(catalog, eligibility);
    }

    public List<EligibilityReason> getLastReasons() { return lastReasons; }

    public List<String> getLastErrors() {
        List<String> messages = new ArrayList<>();
        for (EligibilityReason reason : lastReasons) {
            messages.add(reason.message());
        }
        return List.copyOf(messages);
    }

    public WaitlistManager getWaitlist() { return waitlist; }

    public List<Registration> getRegistrationHistory() { return List.copyOf(history); }

    public Registration getActiveRegistration(Student student, CourseOffering offering) {
        return active.get(key(student, offering));
    }

    public List<EligibilityReason> checkEligibility(Student student, CourseOffering offering) {
        return eligibility.check(student, offering);
    }

    public ScheduleResult checkSchedule(Student student, List<CourseOffering> proposed) {
        return planner.check(student, proposed);
    }

    /** Priority registration: create REQUESTED without taking a seat. */
    public Registration requestRegistration(Student student, CourseOffering offering) {
        RegistrationKey key = key(student, offering);
        if (active.containsKey(key)) {
            throw new IllegalStateException("Student already has an active registration for this CRN");
        }
        // Being full can lead to a waitlist; every other eligibility failure blocks the request.
        List<EligibilityReason> blockers = checkEligibility(student, offering).stream()
                .filter(r -> r.rule() != EligibilityRule.SECTION_FULL).toList();
        if (!blockers.isEmpty()) {
            throw new IllegalStateException("Registration is not eligible: " + blockers);
        }
        if (!offering.hasOpenSeats() && !waitlistingEnabled()) {
            throw new IllegalStateException("Section is full and waitlisting is disabled");
        }
        Registration registration = new Registration(student, offering);
        active.put(key, registration);
        history.add(registration);
        audit.record("REQUESTED", student.getId() + " -> " + offering.getCrn());
        return registration;
    }

    /** Batch processing: REQUESTED becomes ENROLLED or WAITLISTED. */
    public void processRequest(Registration registration) {
        requireActive(registration);
        if (!(registration.state() instanceof Registration.Requested)) {
            throw new IllegalStateException("Only a requested registration can be processed");
        }
        CourseOffering offering = registration.offering();
        List<EligibilityReason> blockers = checkEligibility(registration.student(), offering).stream()
                .filter(r -> r.rule() != EligibilityRule.SECTION_FULL).toList();
        if (!blockers.isEmpty()) {
            throw new IllegalStateException("Batch cannot enroll this request: " + blockers);
        }
        if (offering.hasOpenSeats()) {
            registration.enroll();
            registration.student().enroll(offering);
            audit.record("ENROLLED", registration.getStudentId() + " -> " + registration.getCrn());
            notifications.send(registration.getStudentId(), "Enrollment confirmed",
                    "You are enrolled in " + offering.getCourse().getCode() + ".");
        } else {
            if (!waitlistingEnabled()) {
                throw new IllegalStateException("Section is full and waitlisting is disabled");
            }
            waitlist.add(registration.getCrn(), registration.getStudentId());
            registration.waitlist(waitlist.positionOf(registration.getCrn(), registration.getStudentId()));
            audit.record("WAITLISTED", registration.getStudentId() + " -> " + registration.getCrn());
        }
    }

    /** Compatibility with Milestones 1 and 2: request and process immediately. */
    public boolean register(Student student, CourseOffering offering) {
        if (active.containsKey(key(student, offering))) {
            lastReasons = List.of(new EligibilityReason(EligibilityRule.ALREADY_ENROLLED,
                    "Already has an active registration for this CRN"));
            return false;
        }
        lastReasons = checkEligibility(student, offering);
        boolean onlyFull = lastReasons.size() == 1
                && lastReasons.get(0).rule() == EligibilityRule.SECTION_FULL;
        if (!lastReasons.isEmpty() && !(onlyFull && waitlistingEnabled())) {
            return false;
        }
        Registration request = requestRegistration(student, offering);
        processRequest(request);
        if (request.state() instanceof Registration.Waitlisted waiting) {
            lastReasons = List.of(new EligibilityReason(EligibilityRule.SECTION_FULL,
                    "Section full; added to waitlist at position " + waiting.initialPosition()));
            return false;
        }
        lastReasons = List.of();
        return true;
    }

    /** The old drop signature means an immediate before-deadline drop. */
    public void drop(Student student, CourseOffering offering) {
        drop(student, offering, LocalDate.now(), LocalDate.now());
    }

    /** Requests and waitlist places can be cancelled anytime; enrolled drops have a deadline. */
    public void drop(Student student, CourseOffering offering,
                     LocalDate date, LocalDate deadline) {
        Objects.requireNonNull(date);
        Objects.requireNonNull(deadline);
        Registration registration = requireActive(student, offering);
        boolean enrolled = registration.state() instanceof Registration.Enrolled;
        boolean waiting = registration.state() instanceof Registration.Waitlisted;
        if (enrolled && date.isAfter(deadline)) {
            throw new IllegalStateException("After the drop deadline, use withdraw");
        }
        if (enrolled) {
            requireEnrolledInStudent(registration);
        }
        registration.drop(); // An illegal state fails here, before side effects.
        active.remove(key(student, offering));
        if (waiting) {
            waitlist.remove(registration.getCrn(), registration.getStudentId());
        }
        if (enrolled) {
            releaseSeat(registration);
        }
        audit.record("DROPPED", registration.getStudentId() + " -> " + registration.getCrn());
        if (enrolled) {
            promoteNext(registration.getCrn(), registration.offering());
        }
    }

    /** Only ENROLLED may withdraw, and only after the deadline. */
    public void withdraw(Student student, CourseOffering offering,
                         String reason, LocalDate date, LocalDate deadline, int term) {
        Objects.requireNonNull(date);
        Objects.requireNonNull(deadline);
        Registration registration = requireActive(student, offering);
        if (!date.isAfter(deadline)) {
            throw new IllegalStateException("Before or on the deadline, use drop");
        }
        if (!(registration.state() instanceof Registration.Enrolled)) {
            throw new IllegalStateException("Only an enrolled student can withdraw");
        }
        requireEnrolledInStudent(registration);
        registration.withdraw(reason, date);
        active.remove(key(student, offering));
        releaseSeat(registration);
        student.getTranscript().add(new TranscriptEntry(
                registration.offering().getCourse().getCode(), Grade.W, term));
        audit.record("WITHDRAWN", registration.getStudentId() + " -> " + registration.getCrn());
        promoteNext(registration.getCrn(), registration.offering());
    }

    private void promoteNext(String crn, CourseOffering offering) {
        while (offering.hasOpenSeats()) {
            String nextId = waitlist.peekNext(crn);
            if (nextId == null) return;
            Registration next = active.get(new RegistrationKey(nextId, crn));
            if (next == null || !(next.state() instanceof Registration.Waitlisted)) {
                waitlist.promoteNext(crn); // Remove a stale queue entry.
                continue;
            }
            List<EligibilityReason> blockers = checkEligibility(next.student(), next.offering())
                    .stream().filter(r -> r.rule() != EligibilityRule.SECTION_FULL).toList();
            if (!blockers.isEmpty()) {
                return; // Keep this student's place rather than bypass eligibility.
            }
            waitlist.promoteNext(crn);
            next.enroll();
            next.student().enroll(next.offering());
            audit.record("ENROLLED", next.getStudentId() + " -> " + crn);
            notifications.send(next.getStudentId(), "Enrollment confirmed",
                    "A seat opened in " + next.offering().getCourse().getCode() + ".");
        }
    }

    private RegistrationKey key(Student student, CourseOffering offering) {
        return new RegistrationKey(Objects.requireNonNull(student).getId(),
                Objects.requireNonNull(offering).getCrn());
    }

    private Registration requireActive(Student student, CourseOffering offering) {
        Registration registration = active.get(key(student, offering));
        if (registration == null) {
            throw new IllegalStateException("No active registration for this student and CRN");
        }
        return registration;
    }

    private void requireActive(Registration registration) {
        Objects.requireNonNull(registration);
        if (active.get(new RegistrationKey(registration.getStudentId(),
                registration.getCrn())) != registration) {
            throw new IllegalStateException("This registration is no longer active");
        }
    }

    private void requireEnrolledInStudent(Registration registration) {
        if (!registration.student().getCurrentEnrollments().contains(registration.offering())
                || registration.offering().getEnrolled() <= 0) {
            throw new IllegalStateException("Enrollment records are inconsistent");
        }
    }

    private void releaseSeat(Registration registration) {
        registration.student().getCurrentEnrollments().remove(registration.offering());
        CourseOffering offering = registration.offering();
        offering.setEnrolled(offering.getEnrolled() - 1);
    }

    private boolean waitlistingEnabled() {
        return "true".equals(Config.settings.get("waitlist_enabled"));
    }

    // Planning query: never registers or waitlists the student.
    public String describeResult(Student student, CourseOffering offering) {
        List<EligibilityReason> reasons = checkEligibility(student, offering);
        if (reasons.isEmpty()) {
            return student.getName() + " could register for " + offering.getCourse().getCode();
        }
        StringBuilder out = new StringBuilder(student.getName() + " could not register:");
        for (EligibilityReason reason : reasons) {
            out.append("\n  - ").append(reason.rule()).append(": ").append(reason.message());
            if (reason.canRequestOverride()) {
                out.append(" [request override]");
            }
        }
        return out.toString();
    }

    public String formatRosterForAdvising(Roster roster) {
        StringBuilder out = new StringBuilder("Roster " + roster.getCrn() + ":\n");
        for (Student s : roster.getStudents().values()) {
            out.append("  ").append(s.getId()).append(" ").append(s.getName())
               .append(" (").append(s.getCurrentCredits()).append(" cr)\n");
        }
        return out.toString();
    }

    public String exportRosterCsv(Roster roster) {
        StringBuilder out = new StringBuilder("student_id,name,credits\n");
        for (Student s : roster.getStudents().values()) {
            out.append(s.getId()).append(",").append(s.getName()).append(",")
               .append(s.getCurrentCredits()).append("\n");
        }
        return out.toString();
    }
}
