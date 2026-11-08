package dexagg.app.qa043;

import dexagg.core.market.MarketSnapshot;
import dexagg.core.market.MarketStore;
import dexagg.core.market.Pool;
import dexagg.core.market.PoolId;
import dexagg.core.market.QuoteResult;
import dexagg.core.market.Token;
import dexagg.core.market.TokenId;
import jakarta.annotation.PostConstruct;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * QA test-only class for SOLANADEXA-43. It is never part of the product: the acceptance test adds it to the
 * class path of a clean clone with Spring Boot's PropertiesLauncher (loader.path), and the clone is thrown
 * away. It does two things:
 *
 * <ul>
 *   <li>It publishes QA's test market snapshot into the MarketStore bean at start. In mode FULL it publishes
 *       it again every 400 ms with fresh data times, so the pools stay within the freshness limit.</li>
 *   <li>It replaces the Clock bean with a test clock. In mode GAP the clock publishes an empty snapshot when
 *       the quote asks for the time; in mode TOGGLE it alternates two snapshots. QuoteService reads the
 *       market store first and asks for the time second, so the clock publishes a different snapshot after
 *       the store read. That is the R1-1 case of the task, made repeatable from outside.</li>
 * </ul>
 *
 * The mode comes from the environment variable QA043_MODE: FULL (default), GAP, or TOGGLE.
 */
@Configuration
public class Qa043Setup {
    private enum Mode { FULL, GAP, TOGGLE }

    static final String CHAIN = "solana";

    static final TokenId SOL = new TokenId(CHAIN, "So11111111111111111111111111111111111111112");
    static final TokenId USDC = new TokenId(CHAIN, "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v");
    static final TokenId BONK = new TokenId(CHAIN, "DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263");
    static final TokenId DIS_A = new TokenId(CHAIN, "DisA1111111111111111111111111111111111111");
    static final TokenId DIS_B = new TokenId(CHAIN, "DisB1111111111111111111111111111111111111");
    static final TokenId DIS_C = new TokenId(CHAIN, "DisC1111111111111111111111111111111111111");
    static final TokenId DIS_D = new TokenId(CHAIN, "DisD1111111111111111111111111111111111111");
    static final TokenId OLD_A = new TokenId(CHAIN, "OldA1111111111111111111111111111111111111");
    static final TokenId OLD_B = new TokenId(CHAIN, "OldB1111111111111111111111111111111111111");
    static final TokenId LIQ_A = new TokenId(CHAIN, "LiqA1111111111111111111111111111111111111");
    static final TokenId LIQ_B = new TokenId(CHAIN, "LiqB1111111111111111111111111111111111111");
    static final TokenId ONE = new TokenId(CHAIN, "One1111111111111111111111111111111111111");
    static final TokenId TWO = new TokenId(CHAIN, "Two1111111111111111111111111111111111111");

    private final MarketStore store;
    private final Mode mode;
    private final AtomicInteger clockCalls = new AtomicInteger();

    public Qa043Setup(MarketStore store) {
        this.store = store;
        String value = System.getenv("QA043_MODE");
        this.mode = value == null || value.isBlank() ? Mode.FULL : Mode.valueOf(value.trim());
    }

    @PostConstruct
    public void publishFirstSnapshot() {
        switch (mode) {
            case FULL -> store.publish(fullSnapshot());
            case GAP -> store.publish(pairSnapshot('A', Instant.now()));
            case TOGGLE -> store.publish(pairSnapshot('A', Instant.now()));
        }
        if (mode == Mode.FULL) {
            Thread thread = new Thread(this::keepFresh, "qa043-fresh-publisher");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private void keepFresh() {
        while (true) {
            try {
                Thread.sleep(400);
            } catch (InterruptedException stopped) {
                return;
            }
            store.publish(fullSnapshot());
        }
    }

    /** The Clock bean of the quote: a plain system clock in mode FULL, a publishing clock in the other modes. */
    @Bean
    @Primary
    public Clock qaClock() {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                Instant now = Instant.now();
                if (mode == Mode.GAP) {
                    store.publish(MarketSnapshot.Companion.getEMPTY());
                } else if (mode == Mode.TOGGLE) {
                    char next = clockCalls.incrementAndGet() % 2 == 1 ? 'B' : 'A';
                    store.publish(pairSnapshot(next, now));
                }
                return now;
            }
        };
    }

    /** All fixtures of the quote API tests. Fresh pools are 2 s old; the old pair is 1 h old. */
    private MarketSnapshot fullSnapshot() {
        Instant fresh = Instant.now().minusMillis(2_000);
        // One pool of the two-hop route is older but still fresh, so the route age must show this one.
        Instant olderFresh = Instant.now().minusMillis(8_000);
        Instant old = Instant.now().minusSeconds(3_600);
        Map<TokenId, Token> tokens = new HashMap<>();
        List<Pool> pools = new ArrayList<>();
        token(tokens, SOL, "SOL", 9);
        token(tokens, USDC, "USDC", 6);
        token(tokens, BONK, "BONK", 5);
        token(tokens, DIS_A, "DISA", 9);
        token(tokens, DIS_B, "DISB", 9);
        token(tokens, DIS_C, "DISC", 9);
        token(tokens, DIS_D, "DISD", 9);
        token(tokens, OLD_A, "OLDA", 9);
        token(tokens, OLD_B, "OLDB", 9);
        token(tokens, LIQ_A, "LIQA", 9);
        token(tokens, LIQ_B, "LIQB", 9);

        pools.add(pool("qa-pool-sol-usdc", SOL, USDC, fresh, false));
        pools.add(pool("qa-pool-usdc-bonk", USDC, BONK, olderFresh, false));
        pools.add(pool("qa-pool-dis-ab", DIS_A, DIS_B, fresh, false));
        pools.add(pool("qa-pool-dis-cd", DIS_C, DIS_D, fresh, false));
        pools.add(pool("qa-pool-old", OLD_A, OLD_B, old, false));
        pools.add(pool("qa-pool-liq", LIQ_A, LIQ_B, fresh, true));
        return new MarketSnapshot(pools, tokens);
    }

    /** The one-snapshot pair: snapshot A and snapshot B hold the same mints with other symbols, decimals, and pool. */
    private MarketSnapshot pairSnapshot(char which, Instant dataTime) {
        Map<TokenId, Token> tokens = new HashMap<>();
        List<Pool> pools = new ArrayList<>();
        if (which == 'A') {
            token(tokens, ONE, "ONE-A", 9);
            token(tokens, TWO, "TWO-A", 6);
            pools.add(pool("qa-pool-a", ONE, TWO, dataTime, false));
        } else {
            token(tokens, ONE, "ONE-B", 4);
            token(tokens, TWO, "TWO-B", 2);
            pools.add(pool("qa-pool-b", ONE, TWO, dataTime, false));
        }
        return new MarketSnapshot(pools, tokens);
    }

    private static void token(Map<TokenId, Token> tokens, TokenId id, String symbol, int decimals) {
        tokens.put(id, new Token(id, symbol, decimals));
    }

    private static QaPool pool(String address, TokenId a, TokenId b, Instant dataTime, boolean refuses) {
        return new QaPool(address, a, b, dataTime, refuses);
    }

    /** A test pool with 1:1 exact input output; no fee. It refuses the amount when the test needs that. */
    static final class QaPool implements Pool {
        private final PoolId id;
        private final TokenId a;
        private final TokenId b;
        private final Instant dataTime;
        private final boolean refuses;

        QaPool(String address, TokenId a, TokenId b, Instant dataTime, boolean refuses) {
            this.id = new PoolId(CHAIN, address);
            this.a = a;
            this.b = b;
            this.dataTime = dataTime;
            this.refuses = refuses;
        }

        @Override
        public PoolId getId() {
            return id;
        }

        @Override
        public String getDex() {
            return "QA DEX";
        }

        @Override
        public TokenId getTokenA() {
            return a;
        }

        @Override
        public TokenId getTokenB() {
            return b;
        }

        @Override
        public Instant getDataTime() {
            return dataTime;
        }

        @Override
        public QuoteResult quote(TokenId input, BigInteger amountIn) {
            if (refuses) return QuoteResult.NotEnoughLiquidity.INSTANCE;
            return new QuoteResult.Filled(amountIn);
        }
    }
}
