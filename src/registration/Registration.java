package registration;

import java.time.LocalDate;
import java.util.Objects;

/** One registration attempt with only the data its current state can have. */
public final class Registration {
    public sealed interface State permits Requested, Enrolled, Waitlisted, Dropped, Withdrawn { }

    public record Requested() implements State { }
    public record Enrolled() implements State { }
    public record Waitlisted(int initialPosition) implements State {
        public Waitlisted {
            if (initialPosition < 1) {
                throw new IllegalArgumentException("Waitlist position must be positive");
            }
        }
    }
    public record Dropped() implements State { }
    public record Withdrawn(String reason, LocalDate date) implements State {
        public Withdrawn {
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("Withdrawal reason is required");
            }
            Objects.requireNonNull(date, "Withdrawal date is required");
        }
    }

    private final Student student;
    private final CourseOffering offering;
    private State state = new Requested();

    public Registration(Student student, CourseOffering offering) {
        this.student = Objects.requireNonNull(student);
        this.offering = Objects.requireNonNull(offering);
    }

    public Student student() { return student; }
    public CourseOffering offering() { return offering; }
    public String getStudentId() { return student.getId(); }
    public String getCrn() { return offering.getCrn(); }
    public State state() { return state; }

    // Package-private: the service coordinates seats, waitlists, and transcripts.
    void enroll() { moveTo(new Enrolled()); }
    void waitlist(int position) { moveTo(new Waitlisted(position)); }
    void drop() { moveTo(new Dropped()); }
    void withdraw(String reason, LocalDate date) { moveTo(new Withdrawn(reason, date)); }

    /** The only transition table. Finished registrations cannot change. */
    private void moveTo(State next) {
        boolean allowed =
                (state instanceof Requested
                        && (next instanceof Enrolled || next instanceof Waitlisted
                                || next instanceof Dropped))
                || (state instanceof Waitlisted
                        && (next instanceof Enrolled || next instanceof Dropped))
                || (state instanceof Enrolled
                        && (next instanceof Dropped || next instanceof Withdrawn));
        if (!allowed) {
            throw new IllegalStateException("Illegal registration transition: "
                    + state.getClass().getSimpleName() + " -> "
                    + next.getClass().getSimpleName());
        }
        state = next;
    }
}
