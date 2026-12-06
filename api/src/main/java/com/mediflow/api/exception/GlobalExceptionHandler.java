package com.mediflow.api.exception;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mediflow.api.entity.CodedEnum;
import java.sql.SQLException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.ValueInstantiationException;

/**
 * Turns every error into an RFC 9457 problem JSON body ({@code application/problem+json}).
 *
 * <p>The base class already covers Spring MVC's own exceptions (malformed JSON, wrong HTTP
 * method, type mismatches, unknown paths, ...). This class adds validation details and the
 * application's exceptions.
 *
 * <p>Rejected values are never echoed to the client or logged: free text sent in a coded field
 * (for example {@code gender}) can hold patient data, and the client already knows what it sent.
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    /**
     * One invalid field. {@code allowedValues} lists the accepted FHIR codes when the field is a
     * coded value, and is left out otherwise.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FieldViolation(String field, String message, List<String> allowedValues) {

        public FieldViolation(String field, String message) {
            this(field, message, null);
        }
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<FieldViolation> violations = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> new FieldViolation(error.getField(), error.getDefaultMessage(),
                        allowedValuesOrNull(ex.getBindingResult().getFieldType(error.getField()))))
                .toList();

        ProblemDetail body = ex.getBody();
        body.setTitle("Validation failed");
        body.setDetail("One or more fields are invalid");
        body.setProperty("errors", violations);
        return handleExceptionInternal(ex, body, headers, status, request);
    }

    /**
     * A JSON body that parses but has a value of the wrong type, such as an unknown
     * {@code "gender"} code or a malformed {@code birthDate}. Names the field (as a JSON path such
     * as {@code items[0].gender}) and, for coded values, lists the allowed codes. Malformed JSON
     * keeps Spring's generic answer.
     */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        DatabindException databind = findCause(ex, DatabindException.class);
        String field = databind == null ? "" : jsonPath(databind);
        if (field.isEmpty()) {
            return super.handleHttpMessageNotReadable(ex, headers, status, request);
        }
        FieldViolation violation = invalidValue(field, targetType(databind), "has an invalid value");
        return handleExceptionInternal(ex, validationProblem(violation), headers, status, request);
    }

    /**
     * A query parameter or path variable that cannot be converted, such as {@code ?status=done} or
     * {@code ?doctorId=abc}. Replaces Spring's default detail, which echoes the rejected value.
     */
    @Override
    protected ResponseEntity<Object> handleTypeMismatch(
            TypeMismatchException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        Class<?> type = ex.getRequiredType();
        String fallback = expectedFormat(type);
        String field = ex.getPropertyName() == null ? "" : ex.getPropertyName();
        FieldViolation violation = invalidValue(field, type, fallback);
        return handleExceptionInternal(ex, validationProblem(violation), headers, HttpStatus.BAD_REQUEST, request);
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    ProblemDetail handleNotFound(ResourceNotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "Resource not found", ex.getMessage());
    }

    @ExceptionHandler(ConflictException.class)
    ProblemDetail handleConflict(ConflictException ex) {
        return problem(HttpStatus.CONFLICT, "Conflict", ex.getMessage());
    }

    @ExceptionHandler(UnprocessableEntityException.class)
    ProblemDetail handleUnprocessable(UnprocessableEntityException ex) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "Unprocessable request", ex.getMessage());
    }

    /**
     * Database constraint violations, e.g. a double booking that raced past the service check.
     * Known constraints get a specific message; the raw database error is only logged.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail handleDataIntegrity(DataIntegrityViolationException ex) {
        Throwable root = ex.getMostSpecificCause();
        String sqlState = root instanceof SQLException sql ? sql.getSQLState() : null;
        // Only the first line of the database message: it names the table and constraint, while
        // the following "Detail:" lines contain row values (patient ids, emails, times).
        String summary = firstLine(root.getMessage());
        String constraint = constraintName(ex, summary);
        log.warn("Data integrity violation: constraint={} sqlState={}", constraint, sqlState);
        return problem(HttpStatus.CONFLICT, "Conflict", ConstraintMessages.forViolation(constraint, summary));
    }

    /**
     * The database aborted the transaction because of a concurrent one: a deadlock (40P01), for
     * example when two bookings insert into the same exclusion constraint at once, a serialization
     * failure (40001) or a lock timeout. Retrying is safe and gets a specific answer.
     *
     * <p>This also catches optimistic locking failures. No entity has {@code @Version} yet; when one
     * does, that case needs its own answer, because the client must re-read before retrying.
     */
    @ExceptionHandler(ConcurrencyFailureException.class)
    ProblemDetail handleConcurrencyFailure(ConcurrencyFailureException ex) {
        Throwable root = ex.getMostSpecificCause();
        String sqlState = root instanceof SQLException sql ? sql.getSQLState() : null;
        log.warn("Concurrency failure: sqlState={}", sqlState);
        return problem(HttpStatus.CONFLICT, "Conflict", ConstraintMessages.CONCURRENT_CHANGE);
    }

    /** Last resort: log the details, but never leak them to the client. */
    @ExceptionHandler(Exception.class)
    ProblemDetail handleUnexpected(Exception ex) {
        log.error("Unhandled exception", ex);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Internal server error", "An unexpected error occurred");
    }

    /** Field name and type only: the exception messages contain the rejected value. */
    private static FieldViolation invalidValue(String field, Class<?> type, String fallbackMessage) {
        log.debug("Rejected value: field={} type={}", field, type == null ? null : type.getSimpleName());
        List<String> codes = CodedEnum.codes(type);
        if (codes.isEmpty()) {
            return new FieldViolation(field, fallbackMessage);
        }
        return new FieldViolation(field, "must be one of " + String.join(", ", codes), codes);
    }

    /** Describes the expected format in client terms, never as a Java type name. */
    private static String expectedFormat(Class<?> type) {
        if (type == Long.class || type == long.class || type == Integer.class || type == int.class) {
            return "must be a whole number";
        }
        if (type == java.time.Instant.class) {
            return "must be an ISO-8601 date-time with an offset";
        }
        if (type == java.time.LocalDate.class) {
            return "must be a date (YYYY-MM-DD)";
        }
        return "has an invalid value";
    }

    private static List<String> allowedValuesOrNull(Class<?> type) {
        List<String> codes = CodedEnum.codes(type);
        return codes.isEmpty() ? null : codes;
    }

    private static ProblemDetail validationProblem(FieldViolation violation) {
        ProblemDetail problem = problem(HttpStatus.BAD_REQUEST, "Validation failed", "One or more fields are invalid");
        problem.setProperty("errors", List.of(violation));
        return problem;
    }

    private static Class<?> targetType(DatabindException ex) {
        if (ex instanceof MismatchedInputException mismatch) {
            return mismatch.getTargetType();
        }
        if (ex instanceof ValueInstantiationException instantiation && instantiation.getType() != null) {
            return instantiation.getType().getRawClass();
        }
        return null;
    }

    /** The JSON path of the offending value as the client wrote it, e.g. {@code items[0].gender}. */
    private static String jsonPath(DatabindException ex) {
        StringBuilder path = new StringBuilder();
        for (JacksonException.Reference ref : ex.getPath()) {
            if (ref.getPropertyName() != null) {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(ref.getPropertyName());
            } else if (ref.getIndex() >= 0) {
                path.append('[').append(ref.getIndex()).append(']');
            }
        }
        return path.toString();
    }

    private static <T extends Throwable> T findCause(Throwable ex, Class<T> type) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        return null;
    }

    private static final Pattern CONSTRAINT_NAME = Pattern.compile("constraint \"([^\"]+)\"");

    /** Prefers the name Hibernate extracted; falls back to the database message's summary line. */
    private static String constraintName(Throwable ex, String summary) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException cve && cve.getConstraintName() != null) {
                return cve.getConstraintName();
            }
        }
        Matcher matcher = CONSTRAINT_NAME.matcher(summary);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "";
        }
        int newline = message.indexOf('\n');
        return newline < 0 ? message : message.substring(0, newline);
    }

    private static ProblemDetail problem(HttpStatus status, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        return problem;
    }
}
