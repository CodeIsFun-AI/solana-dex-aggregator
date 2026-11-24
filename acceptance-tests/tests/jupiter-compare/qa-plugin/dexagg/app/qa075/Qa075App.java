package dexagg.app.qa075;

import dexagg.app.DexAggApplication;
import org.springframework.boot.SpringApplication;

/**
 * QA test-only start for the comparison endpoint tests (technical-standards.md 10, "a plain Spring context made
 * in a test creates the indexer but does not start it"). The acceptance tests add this class to the class path
 * of a clean clone with Spring Boot's PropertiesLauncher (loader.path, loader.main) and start it from the
 * outside. It starts the Spring context and its web server, but never starts the indexer. So the comparison
 * endpoint runs against QA's own market snapshot (Qa075Setup) and a fake Jupiter, with no database, no RPC
 * provider, and no mainnet.
 */
public final class Qa075App {
    private Qa075App() {}

    public static void main(String[] args) {
        SpringApplication.run(DexAggApplication.class, args);
    }
}
