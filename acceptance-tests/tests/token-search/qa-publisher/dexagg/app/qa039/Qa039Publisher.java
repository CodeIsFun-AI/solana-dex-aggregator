package dexagg.app.qa039;

import dexagg.core.market.MarketSnapshot;
import dexagg.core.market.MarketStore;
import dexagg.core.market.Pool;
import dexagg.core.market.PoolId;
import dexagg.core.market.QuoteResult;
import dexagg.core.market.Token;
import dexagg.core.market.TokenId;
import jakarta.annotation.PostConstruct;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * QA test-only class for SOLANADEXA-39. Never part of the product; added by loader.path.
 * It publishes a test snapshot into the MarketStore bean when the service starts,
 * unless the environment variable QA039_EMPTY is set (then the store stays empty).
 */
@Component
public class Qa039Publisher {
    private final MarketStore store;

    public Qa039Publisher(MarketStore store) {
        this.store = store;
    }

    static final class QaPool implements Pool {
        private final PoolId id;
        private final TokenId a;
        private final TokenId b;

        QaPool(String address, TokenId a, TokenId b) {
            this.id = new PoolId("solana", address);
            this.a = a;
            this.b = b;
        }

        public PoolId getId() { return id; }
        public String getDex() { return "QA DEX"; }
        public TokenId getTokenA() { return a; }
        public TokenId getTokenB() { return b; }
        public Instant getDataTime() { return Instant.parse("2026-11-02T10:00:00Z"); }
        public QuoteResult quote(TokenId input, BigInteger amountIn) { return new QuoteResult.Filled(amountIn); }
    }

    @PostConstruct
    public void publish() {
        if (System.getenv("QA039_EMPTY") != null) {
            return;
        }
        TokenId sol = new TokenId("solana", "So11111111111111111111111111111111111111112");
        Map<TokenId, Token> map = new HashMap<>();
        map.put(sol, new Token(sol, "SOL", 9));
        List<Pool> pools = new ArrayList<>();
        String[][] pooled = {
            {"EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", "USDC", "6"},
            {"7kbnvuGBxxj8AG9qp8Scn56muWGaRaFqxg1FsRp3PaFT", "USDC", "6"},
            {"Bn9vWqd2X1aJjaoHt8ZZnyZqhxkS3gCfWRcCZmQmPzSS", "usdc", "8"},
            {"9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin", "", "5"},
            {"EKpQGSJtjMFqKZ9KQanSqYXRcF8fBopzLHYxdM65zcjm", "WIF", "6"},
            {"DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263", "A".repeat(64), "0"},
        };
        int n = 0;
        for (String[] t : pooled) {
            TokenId id = new TokenId("solana", t[0]);
            map.put(id, new Token(id, t[1], Integer.parseInt(t[2])));
            pools.add(new QaPool("pool" + n++, sol, id));
        }
        // A token in the token map that has no pool: it must never be found.
        TokenId ghost = new TokenId("solana", "HhJpBhRRn4g56VmyYt9xT5Rg6hT5f7xYDvgcPzkPz2Mx");
        map.put(ghost, new Token(ghost, "GHOST", 6));
        store.publish(new MarketSnapshot(pools, map));
    }
}
