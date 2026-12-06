package com.mediflow.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.jayway.jsonpath.JsonPath;
import com.mediflow.api.entity.Doctor;
import com.mediflow.api.entity.Gender;
import com.mediflow.api.entity.Patient;
import com.mediflow.api.exception.ConstraintMessages;
import com.mediflow.api.repository.AppointmentRepository;
import com.mediflow.api.repository.DoctorRepository;
import com.mediflow.api.repository.PatientRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Two booking requests for the same slot, sent at the same time through the real HTTP server, so
 * each runs in its own request thread and transaction. Exactly one may win.
 *
 * <p>Without help, the loser is usually stopped by the service-level overlap check and the database
 * constraint is never reached. So both requests run the real checks and then wait for each other
 * at a barrier right before the INSERT: both see a free slot, and only the V2 exclusion constraint
 * can stop the second one. Depending on timing the loser gets the constraint's overlap message or,
 * if Postgres resolves a deadlock between the two inserts, the retry message. Never a 500.
 *
 * <p>Not {@code @Transactional}: the requests must commit, so this class deletes its own rows.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class ParallelBookingIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final long BARRIER_TIMEOUT_SECONDS = 15;
    /** Longer than the barrier, so a request stuck there fails with its own response, not a bare timeout. */
    private static final long RESPONSE_TIMEOUT_SECONDS = 2 * BARRIER_TIMEOUT_SECONDS;

    @Autowired
    RestTestClient client;

    @MockitoSpyBean
    AppointmentRepository appointmentRepository;

    @Autowired
    PatientRepository patients;

    @Autowired
    DoctorRepository doctors;

    @Autowired
    JdbcTemplate jdbc;

    private final List<Long> patientIds = new ArrayList<>();
    private final List<Long> doctorIds = new ArrayList<>();
    private Instant start;

    @BeforeEach
    void holdBothRequestsJustBeforeTheInsert() {
        // A slot no other test uses, a few days out.
        start = Instant.now().plus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS)
                .plus(SEQ.incrementAndGet(), ChronoUnit.HOURS);

        // existsPatientOverlap is the last check before the INSERT. A request that never gets
        // here makes the other one time out at the barrier, failing the test instead of hanging.
        // The spy wraps Spring Data's interface proxy, so the real query is reached through the
        // spy's default answer (which delegates to the proxy), not callRealMethod.
        Answer<?> realQuery = mockingDetails(appointmentRepository).getMockCreationSettings().getDefaultAnswer();
        CyclicBarrier bothPassedTheChecks = new CyclicBarrier(2);
        willAnswer(invocation -> {
            Object result = realQuery.answer(invocation);
            bothPassedTheChecks.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return result;
        }).given(appointmentRepository).existsPatientOverlap(any(), any(), any(), any());
    }

    @AfterEach
    void cleanUp() {
        Long[] p = patientIds.toArray(Long[]::new);
        Long[] d = doctorIds.toArray(Long[]::new);
        jdbc.update("DELETE FROM appointment WHERE patient_id = ANY(?) OR doctor_id = ANY(?)", p, d);
        jdbc.update("DELETE FROM patient WHERE id = ANY(?)", (Object) p);
        jdbc.update("DELETE FROM doctor WHERE id = ANY(?)", (Object) d);
    }

    /**
     * Both tests really hit the exclusion constraint (and sometimes a deadlock), which Hibernate logs.
     * logServerErrorDetail=false must keep the constraint's key values (patient ids, times) out.
     */
    @AfterEach
    void noRowValuesInTheLog(CapturedOutput output) {
        assertThat(output).doesNotContain("Key (").doesNotContain("Detail:");
    }

    @Test
    void sameDoctorSameSlotFromTwoPatientsExactlyOneWins() throws Exception {
        long doctor = doctor();
        List<EntityExchangeResult<String>> results = bookConcurrently(
                body(patient(), doctor), body(patient(), doctor));

        long winnerId = assertOneCreatedAndOneConflict(results, ConstraintMessages.DOCTOR_OVERLAP);
        assertThat(bookedIds("doctor_id", doctor)).containsExactly(winnerId);
    }

    @Test
    void samePatientSameSlotWithTwoDoctorsExactlyOneWins() throws Exception {
        long patient = patient();
        List<EntityExchangeResult<String>> results = bookConcurrently(
                body(patient, doctor()), body(patient, doctor()));

        long winnerId = assertOneCreatedAndOneConflict(results, ConstraintMessages.PATIENT_OVERLAP);
        assertThat(bookedIds("patient_id", patient)).containsExactly(winnerId);
    }

    /** Releases both requests at the same moment and waits for both responses. */
    private List<EntityExchangeResult<String>> bookConcurrently(String... bodies) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<EntityExchangeResult<String>>> futures = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(bodies.length);
        try {
            for (String body : bodies) {
                futures.add(executor.submit(() -> {
                    go.await();
                    return client.post().uri("/api/appointments")
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(body)
                            .exchange()
                            .returnResult(String.class);
                }));
            }
            go.countDown();
            List<EntityExchangeResult<String>> results = new ArrayList<>();
            for (Future<EntityExchangeResult<String>> future : futures) {
                results.add(future.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            // Interrupts a stuck request instead of waiting for it, as close() would. No-op on success.
            executor.shutdownNow();
        }
    }

    /** @return the id of the appointment that was created */
    private long assertOneCreatedAndOneConflict(List<EntityExchangeResult<String>> results, String overlapMessage) {
        // Both requests reached the barrier, so neither was stopped by the service-level check.
        verify(appointmentRepository, times(2)).existsPatientOverlap(any(), any(), any(), any());

        List<EntityExchangeResult<String>> sorted = results.stream()
                .sorted(Comparator.comparingInt(r -> r.getStatus().value()))
                .toList();
        assertThat(sorted).extracting(r -> r.getStatus().value()).containsExactly(201, 409);

        EntityExchangeResult<String> loser = sorted.get(1);
        assertThat(loser.getResponseHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        String detail = JsonPath.read(loser.getResponseBody(), "$.detail");
        assertThat(detail).isIn(overlapMessage, ConstraintMessages.CONCURRENT_CHANGE);

        return ((Number) JsonPath.read(sorted.get(0).getResponseBody(), "$.id")).longValue();
    }

    private List<Long> bookedIds(String column, long id) {
        return jdbc.queryForList(
                "SELECT id FROM appointment WHERE " + column + " = ? AND start_time = ? AND status = 'booked'",
                Long.class, id, start.atOffset(ZoneOffset.UTC));
    }

    private String body(long patientId, long doctorId) {
        return """
                {"patientId": %d, "doctorId": %d, "start": "%s", "end": "%s"}
                """.formatted(patientId, doctorId, start, start.plus(30, ChronoUnit.MINUTES));
    }

    private long patient() {
        int n = SEQ.incrementAndGet();
        Patient patient = new Patient();
        patient.setGivenName("Parallel" + n);
        patient.setFamilyName("Patient");
        patient.setBirthDate(LocalDate.of(1985, 5, 5));
        patient.setGender(Gender.UNKNOWN);
        patient.setEmail("parallel.patient." + n + "." + System.nanoTime() + "@example.com");
        long id = patients.save(patient).getId();
        patientIds.add(id);
        return id;
    }

    private long doctor() {
        int n = SEQ.incrementAndGet();
        Doctor doctor = new Doctor();
        doctor.setGivenName("Parallel" + n);
        doctor.setFamilyName("Doctor");
        doctor.setSpecialty("General Practice");
        doctor.setEmail("parallel.doctor." + n + "." + System.nanoTime() + "@example.com");
        long id = doctors.save(doctor).getId();
        doctorIds.add(id);
        return id;
    }
}
