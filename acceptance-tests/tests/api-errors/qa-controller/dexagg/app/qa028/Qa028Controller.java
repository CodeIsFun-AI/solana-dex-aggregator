package dexagg.app.qa028;

import dexagg.app.web.ApiErrorCode;
import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * QA test-only controller for SOLANADEXA-28. It is never part of the product:
 * the acceptance test compiles it against the service jar and adds it to the
 * class path with Spring Boot's PropertiesLauncher (loader.path) at start.
 * It uses the product's own way for a controller to answer with a code.
 */
@RestController
public class Qa028Controller {

    /** Answers with the given 8.1 error code, the way a real controller does. */
    @GetMapping("/api/v1/qa-028/error/{code}")
    public ResponseEntity<?> error(@PathVariable("code") String code) {
        return ApiErrorCode.valueOf(code).toResponse();
    }

    /** An unexpected unchecked exception, with a cause. */
    @GetMapping("/api/v1/qa-028/throw-unchecked")
    public String throwUnchecked() {
        throw new IllegalStateException("QA-28-SECRET-UNCHECKED", new IOException("QA-28-SECRET-CAUSE"));
    }

    /** An unexpected checked exception. */
    @GetMapping("/api/v1/qa-028/throw-checked")
    public String throwChecked() throws IOException {
        throw new IOException("QA-28-SECRET-CHECKED");
    }

    /** A JSON answer with a camelCase field, a null field, and two points in time. */
    @GetMapping("/api/v1/qa-028/json")
    public Sample json() {
        return new Sample(
                1234L,
                null,
                Instant.parse("2026-11-01T10:15:30.123Z"),
                OffsetDateTime.of(2026, 11, 1, 12, 15, 30, 0, ZoneOffset.ofHours(2)));
    }

    public record Sample(long dataAgeMs, String missingValue, Instant seenAt, OffsetDateTime changedAt) {}
}
