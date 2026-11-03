package dexagg.app.qa077;

import java.io.IOException;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

/** QA test-only controller for SOLANADEXA-77. Never part of the product; added by loader.path. */
@RestController
public class Qa077Controller {

    @GetMapping("/api/v1/qa-077/get-only")
    public String getOnly() {
        return "ok";
    }

    @GetMapping("/api/v1/qa-077/number")
    public String number(@RequestParam("n") int n) {
        return "n=" + n;
    }

    @GetMapping("/api/v1/qa-077/required")
    public String required(@RequestParam("q") String q) {
        return "q=" + q;
    }

    @PostMapping(value = "/api/v1/qa-077/body", consumes = "application/json")
    public String body(@RequestBody Map<String, Object> body) {
        return "ok";
    }

    @GetMapping("/api/v1/qa-077/plain")
    public String plain() {
        throw new IllegalStateException("QA-77-SECRET-PLAIN");
    }

    @GetMapping("/api/v1/qa-077/disconnect-async") 
    public String disconnectAsync() throws AsyncRequestNotUsableException {
        throw new AsyncRequestNotUsableException("QA-77-SECRET-ASYNC");
    }

    @GetMapping("/api/v1/qa-077/disconnect-pipe")
    public String disconnectPipe() throws IOException {
        throw new IOException("Broken pipe");
    }

    @GetMapping("/api/v1/qa-077/provider-reset")
    public String providerReset() {
        throw new IllegalStateException("QA-77-SECRET-PROVIDER", new IOException("Connection reset by peer"));
    }
}
