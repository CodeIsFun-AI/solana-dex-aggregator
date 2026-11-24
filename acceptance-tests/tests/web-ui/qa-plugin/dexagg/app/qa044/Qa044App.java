package dexagg.app.qa044;

import dexagg.app.DexAggApplication;
import org.springframework.boot.SpringApplication;

/**
 * QA test-only start for SOLANADEXA-44 (technical-standards.md 10, "a plain Spring context made in a test creates
 * the indexer but does not start it"). The acceptance test adds this class to the class path of a clean clone with
 * Spring Boot's PropertiesLauncher (loader.path, loader.main) and starts it from the outside. It starts the Spring
 * context, so the backend serves the web UI (architecture.md 9.1), but it never starts the indexer. So the page can
 * be checked in a browser with its API calls answered in the browser network layer, and no database, no RPC
 * provider, and no mainnet is used.
 */
public final class Qa044App {
    private Qa044App() {}

    public static void main(String[] args) {
        SpringApplication.run(DexAggApplication.class, args);
    }
}