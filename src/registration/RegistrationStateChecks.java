package registration;

import java.time.LocalDate;

/** Small regression checks for the new lifecycle (run with java -cp out registration.RegistrationStateChecks). */
public class RegistrationStateChecks {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void illegal(Runnable operation, String message) {
        try {
            operation.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    public static void main(String[] args) {
        RegistrationService service = new RegistrationService();
        CourseOffering offering = new CourseOffering("STATE100", new Course("STATE101", "States", 4), 1);
        Student first = new Student("STATE-A", "First", "UNDERGRADUATE");
        Student second = new Student("STATE-B", "Second", "UNDERGRADUATE");
        LocalDate deadline = LocalDate.of(2026, 9, 15);

        Registration one = service.requestRegistration(first, offering);
        check(one.state() instanceof Registration.Requested, "Request must be pending");
        check(first.getCurrentCredits() == 0 && offering.getEnrolled() == 0,
                "Requested must not take credits or seats");
        service.processRequest(one);
        check(one.state() instanceof Registration.Enrolled, "Batch must enroll open request");
        check(first.getCurrentCredits() == 4 && offering.getEnrolled() == 1,
                "Enrolled should count for credits and seats");
        illegal(() -> service.processRequest(one), "Processing twice should fail");

        Registration two = service.requestRegistration(second, offering);
        service.processRequest(two);
        check(two.state() instanceof Registration.Waitlisted, "Full section must waitlist");
        check(second.getCurrentCredits() == 0 && service.getWaitlist().size("STATE100") == 1,
                "Waitlisted should not count credits");
        illegal(() -> service.withdraw(second, offering, "Not attending",
                LocalDate.of(2026, 9, 16), deadline, 202609), "Waitlist cannot withdraw");
        illegal(() -> service.drop(first, offering,
                LocalDate.of(2026, 9, 16), deadline), "Late enrolled drop must fail");

        service.drop(first, offering, LocalDate.of(2026, 9, 14), deadline);
        check(one.state() instanceof Registration.Dropped, "Drop is final");
        check(two.state() instanceof Registration.Enrolled && second.getCurrentCredits() == 4,
                "Next waitlisted student must enroll when a seat opens");
        check(first.getTranscript().isEmpty(), "A drop must not put W on transcript");
        illegal(() -> service.drop(first, offering,
                LocalDate.of(2026, 9, 14), deadline), "Dropped cannot drop again");

        LocalDate withdrawalDate = LocalDate.of(2026, 9, 17);
        service.withdraw(second, offering, "Medical leave", withdrawalDate, deadline, 202609);
        check(two.state() instanceof Registration.Withdrawn, "Withdrawal must be final");
        Registration.Withdrawn withdrawal = (Registration.Withdrawn) two.state();
        check(withdrawal.reason().equals("Medical leave")
                && withdrawal.date().equals(withdrawalDate), "Reason and date must be retained");
        check(second.getTranscript().size() == 1
                && second.getTranscript().get(0).getGrade() == Grade.W
                && second.getTranscript().get(0).getTerm() == 202609,
                "Withdrawal needs W and term on transcript");
        check(second.getCurrentCredits() == 0 && offering.getEnrolled() == 0,
                "Withdrawing releases the seat and credits");
        illegal(() -> service.withdraw(second, offering, "Again",
                withdrawalDate, deadline, 202609), "Withdrawn cannot withdraw again");

        Registration repeat = service.requestRegistration(first, offering);
        check(repeat != one && repeat.state() instanceof Registration.Requested,
                "Registering again must create a NEW request");
        service.drop(first, offering, LocalDate.of(2026, 10, 1), deadline);
        check(repeat.state() instanceof Registration.Dropped,
                "Requested may be cancelled after deadline without W");
        check(first.getTranscript().isEmpty(), "Cancel request must not write a transcript grade");
        System.out.println("All registration state checks passed.");
    }
}
