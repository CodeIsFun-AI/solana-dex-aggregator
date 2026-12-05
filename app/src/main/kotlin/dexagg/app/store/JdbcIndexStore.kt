package dexagg.app.store

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.indexer.store.AmountUpdate
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.IndexStoreException
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.indexer.store.StoredToken
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Instant

/** The [IndexStore] on PostgreSQL, schema `dexagg` (architecture.md 7.10). Spring JDBC lives only here (2.2). */
@Component
class JdbcIndexStore(
    private val jdbcTemplate: JdbcTemplate,
    transactionManager: PlatformTransactionManager,
) : IndexStore {
    private val jdbc = JdbcClient.create(jdbcTemplate)
    private val transactions = TransactionTemplate(transactionManager)

    // A separate template with a fetch size: PostgreSQL then streams the rows with a cursor.
    private val streamingTemplate = JdbcTemplate(jdbcTemplate.dataSource!!).apply { fetchSize = FETCH_SIZE }

    override fun loadPools(consumer: (StoredPool) -> Unit) =
        guard("load pools") {
            // A cursor needs a transaction (auto-commit off). The consumer gets each row at once.
            transactions.executeWithoutResult {
                streamingTemplate.query(
                    "SELECT address, dex, mint_a, mint_b, vault_a, vault_b, amount_a, amount_b, amounts_read_at, indexed, " +
                        "spot_price_num, spot_price_den FROM dexagg.pool",
                ) { rs ->
                    consumer(
                        StoredPool(
                            address = Pubkey.fromBase58(rs.getString(1)),
                            dex = rs.getString(2),
                            mintA = Pubkey.fromBase58(rs.getString(3)),
                            mintB = Pubkey.fromBase58(rs.getString(4)),
                            vaultA = Pubkey.fromBase58(rs.getString(5)),
                            vaultB = Pubkey.fromBase58(rs.getString(6)),
                            amountA = rs.getBigDecimal(7)?.toBigIntegerExact(),
                            amountB = rs.getBigDecimal(8)?.toBigIntegerExact(),
                            amountsReadAt = rs.getTimestamp(9)?.toInstant(),
                            indexed = rs.getBoolean(10),
                            spotPrice = spotPrice(rs.getBigDecimal(11), rs.getBigDecimal(12)),
                        ),
                    )
                }
            }
        }

    override fun loadTokens(): List<StoredToken> =
        guard("load tokens") {
            jdbc
                .sql("SELECT mint, token_program, decimals, symbol, read_at FROM dexagg.token")
                .query { rs, _ ->
                    StoredToken(
                        mint = Pubkey.fromBase58(rs.getString(1)),
                        tokenProgram = Pubkey.fromBase58(rs.getString(2)),
                        decimals = rs.getInt(3),
                        symbol = rs.getString(4),
                        readAt = rs.getTimestamp(5).toInstant(),
                    )
                }.list()
        }

    override fun savePools(pools: Collection<StoredPool>) =
        guard("save pools") {
            pools.chunked(IndexStore.MAX_BATCH).forEach { chunk ->
                jdbcTemplate.batchUpdate(
                    "INSERT INTO dexagg.pool (address, dex, mint_a, mint_b, vault_a, vault_b, amount_a, amount_b, " +
                        "amounts_read_at, indexed, spot_price_num, spot_price_den) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                        "ON CONFLICT (address) DO UPDATE SET dex = EXCLUDED.dex, mint_a = EXCLUDED.mint_a, " +
                        "mint_b = EXCLUDED.mint_b, vault_a = EXCLUDED.vault_a, vault_b = EXCLUDED.vault_b, " +
                        "amount_a = EXCLUDED.amount_a, amount_b = EXCLUDED.amount_b, " +
                        "amounts_read_at = EXCLUDED.amounts_read_at, indexed = EXCLUDED.indexed, " +
                        "spot_price_num = EXCLUDED.spot_price_num, spot_price_den = EXCLUDED.spot_price_den",
                    chunk,
                    chunk.size,
                ) { ps, p ->
                    ps.setString(1, p.address.toBase58())
                    ps.setString(2, p.dex)
                    ps.setString(3, p.mintA.toBase58())
                    ps.setString(4, p.mintB.toBase58())
                    ps.setString(5, p.vaultA.toBase58())
                    ps.setString(6, p.vaultB.toBase58())
                    ps.setBigDecimal(7, p.amountA?.toBigDecimal())
                    ps.setBigDecimal(8, p.amountB?.toBigDecimal())
                    ps.setTimestamp(9, p.amountsReadAt?.let(Timestamp::from))
                    ps.setBoolean(10, p.indexed)
                    ps.setBigDecimal(11, p.spotPrice?.numerator?.toBigDecimal())
                    ps.setBigDecimal(12, p.spotPrice?.denominator?.toBigDecimal())
                }
            }
        }

    override fun removePools(addresses: Collection<Pubkey>) =
        guard("remove pools") {
            addresses.chunked(IndexStore.MAX_BATCH).forEach { chunk ->
                jdbcTemplate.batchUpdate("DELETE FROM dexagg.pool WHERE address = ?", chunk, chunk.size) { ps, a ->
                    ps.setString(1, a.toBase58())
                }
            }
        }

    override fun saveAmounts(updates: Collection<AmountUpdate>) =
        guard("save amounts") {
            updates.chunked(IndexStore.MAX_BATCH).forEach { chunk ->
                jdbcTemplate.batchUpdate(
                    "UPDATE dexagg.pool SET amount_a = ?, amount_b = ?, amounts_read_at = ?, " +
                        "spot_price_num = ?, spot_price_den = ? WHERE address = ?",
                    chunk,
                    chunk.size,
                ) { ps, u ->
                    ps.setBigDecimal(1, u.amountA?.toBigDecimal())
                    ps.setBigDecimal(2, u.amountB?.toBigDecimal())
                    ps.setTimestamp(3, u.readAt?.let(Timestamp::from))
                    ps.setBigDecimal(4, u.spotPrice?.numerator?.toBigDecimal())
                    ps.setBigDecimal(5, u.spotPrice?.denominator?.toBigDecimal())
                    ps.setString(6, u.address.toBase58())
                }
            }
        }

    override fun setIndexed(
        addresses: Collection<Pubkey>,
        indexed: Boolean,
    ) = guard("set indexed") {
        addresses.chunked(IndexStore.MAX_BATCH).forEach { chunk ->
            jdbcTemplate.batchUpdate("UPDATE dexagg.pool SET indexed = ? WHERE address = ?", chunk, chunk.size) { ps, a ->
                ps.setBoolean(1, indexed)
                ps.setString(2, a.toBase58())
            }
        }
    }

    override fun saveTokens(tokens: Collection<StoredToken>) =
        guard("save tokens") {
            tokens.chunked(IndexStore.MAX_BATCH).forEach { chunk ->
                jdbcTemplate.batchUpdate(
                    "INSERT INTO dexagg.token (mint, token_program, decimals, symbol, read_at) VALUES (?, ?, ?, ?, ?) " +
                        "ON CONFLICT (mint) DO UPDATE SET token_program = EXCLUDED.token_program, " +
                        "decimals = EXCLUDED.decimals, symbol = EXCLUDED.symbol, read_at = EXCLUDED.read_at",
                    chunk,
                    chunk.size,
                ) { ps, t ->
                    ps.setString(1, t.mint.toBase58())
                    ps.setString(2, t.tokenProgram.toBase58())
                    ps.setInt(3, t.decimals)
                    ps.setString(4, t.symbol)
                    ps.setTimestamp(5, Timestamp.from(t.readAt))
                }
            }
        }

    override fun getState(key: String): String? =
        guard("read state") {
            jdbc
                .sql("SELECT value FROM dexagg.index_state WHERE key = :key")
                .param("key", key)
                .query(String::class.java)
                .optional()
                .orElse(null)
        }

    override fun setState(
        key: String,
        value: String,
    ) = guard("write state") {
        jdbc
            .sql(
                "INSERT INTO dexagg.index_state (key, value) VALUES (:key, :value) " +
                    "ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
            ).param("key", key)
            .param("value", value)
            .update()
        Unit
    }

    override fun isEmpty(): Boolean =
        guard("check saved data") {
            !jdbc
                .sql(
                    "SELECT EXISTS (SELECT 1 FROM dexagg.pool) OR EXISTS (SELECT 1 FROM dexagg.token) " +
                        "OR EXISTS (SELECT 1 FROM dexagg.index_state)",
                ).query(Boolean::class.java)
                .single()
        }

    private fun <T> guard(
        what: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: DataAccessException) {
            throw IndexStoreException("Database error: cannot $what.", e)
        }

    /** The saved spot price of a pool: both columns, or `null` when the pool has none (ADR-024). */
    private fun spotPrice(
        numerator: java.math.BigDecimal?,
        denominator: java.math.BigDecimal?,
    ): PriceFraction? {
        if (numerator == null || denominator == null) return null
        return PriceFraction(numerator.toBigIntegerExact(), denominator.toBigIntegerExact())
    }

    private companion object {
        const val FETCH_SIZE = 1_000
    }
}
