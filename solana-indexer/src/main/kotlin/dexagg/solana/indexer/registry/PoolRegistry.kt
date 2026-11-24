package dexagg.solana.indexer.registry

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.indexer.store.StoredPool
import java.math.BigInteger
import java.time.Instant
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** One pool of the registry, as read at one moment (architecture.md 7.2). */
data class RegistryPool(
    val address: Pubkey,
    val dex: String,
    val mintA: Pubkey,
    val mintB: Pubkey,
    val vaultA: Pubkey,
    val vaultB: Pubkey,
    /** The last read amount of vault A, or `null` (the vault is not priced, or was never read). */
    val amountA: BigInteger? = null,
    /** The last read amount of vault B, or `null`. */
    val amountB: BigInteger? = null,
    /** The time of the last read of the amounts, or `null`. */
    val amountsReadAt: Instant? = null,
    /** The last spot price, if the pool is a price source (architecture.md 7.4), or `null`. */
    val spotPrice: PriceFraction? = null,
    val indexed: Boolean = false,
) {
    /** The keys of the pool, as the DEX adapters give them. */
    fun keys(): PoolKeys = PoolKeys(address, dex, mintA, mintB, vaultA, vaultB)

    /** The form that [dexagg.solana.indexer.store.IndexStore] saves. */
    fun toStored(): StoredPool = StoredPool(address, dex, mintA, mintB, vaultA, vaultB, amountA, amountB, amountsReadAt, indexed, spotPrice)
}

/** Receives one pool in compact form (see [PoolRegistry.forEachCompact]). `id` is the record number; amounts are unsigned 64-bit values. */
internal fun interface CompactPoolConsumer {
    @Suppress("LongParameterList")
    fun accept(
        id: Int,
        tokenA: Int,
        tokenB: Int,
        amountA: Long,
        hasAmountA: Boolean,
        amountB: Long,
        hasAmountB: Boolean,
        spotPrice: PriceFraction?,
        indexed: Boolean,
    )
}

/**
 * One step of the saver's scan for pools that wait to be saved as new (architecture.md 7.10). [nextId] is the record
 * number after the last one examined; the next step starts there.
 */
internal class UnsavedNewBatch(
    val nextId: Int,
    val pools: List<RegistryPool>,
)

/** A range of records of the registry, for a scan that needs the pools one page at a time. */
internal class PoolPage(
    val nextId: Int,
    val pools: List<RegistryPool>,
)

/** Mints and pool addresses of the numbers in a compact scan. */
internal interface TokenView {
    val tokenCount: Int

    fun mint(token: Int): Pubkey

    fun poolAddress(id: Int): Pubkey

    /** The token number of [mint], or -1 when no pool has this mint. */
    fun tokenNumber(mint: Pubkey): Int
}

/**
 * Every known pool of the five DEXes (architecture.md 7.2). The memory is compact: each mint is kept once in a token
 * table and a pool holds the number of it; addresses are 32 bytes; a pool is one fixed record in a byte chunk, so
 * 1.5 million pools take about 250 MB. Lookups: by pool address (open addressing hash table) and by mint (a chain
 * of the pools of each token). Safe for many threads: one read-write lock. A consumer given to [forEach] must not
 * call a changing method of the registry.
 *
 * **Scan rounds** (architecture.md 7.3): [startRound] begins a round. A pool that is added or seen by [add] counts as
 * seen in the current round; [removeUnseen] removes the pools that no scan of the round saw.
 */
class PoolRegistry {
    private val lock = ReentrantReadWriteLock()
    private val records = RecordStore(RECORD_SIZE)
    private val tokenKeys = RecordStore(Pubkey.LENGTH)
    private var tokenTable = IntArray(INITIAL_TABLE_SIZE)
    private var tokenHeads = IntArray(INITIAL_TOKEN_HEADS)
    private var addressTable = IntArray(INITIAL_TABLE_SIZE)
    private val dexNames = ArrayList<String>()
    private val spotPrices = HashMap<Int, PriceFraction>()
    private var freeHead = 0
    private var liveCount = 0
    private var generation = 0
    private var unsavedNew = 0

    /** The number of pools. */
    val size: Int get() = lock.read { liveCount }

    /**
     * The number of live pools that wait to be saved as new (architecture.md 7.10). The mark is one bit in the pool's
     * record, so a million waiting pools add no memory to what the registry already holds.
     */
    val unsavedNewCount: Int get() = lock.read { unsavedNew }

    /** The number of different mints in the token table. */
    val tokenCount: Int get() = lock.read { tokenKeys.count }

    /** The number of pools with a spot price: the price sources (architecture.md 7.4, 7.5). */
    val priceSourceCount: Int get() = lock.read { spotPrices.size }

    /**
     * Adds the pool, if its address is new, and returns true. A known address changes nothing (the keys of a pool
     * never change) and returns false. In both cases the pool counts as seen in the current round.
     */
    fun add(keys: PoolKeys): Boolean =
        lock.write {
            val key = RecordStore.Key.of(keys.address.toBytes())
            val found = find(key)
            if (found >= 0) {
                records.putByte(found, MARK, generation.toByte())
                false
            } else {
                insert(keys, key)
                true
            }
        }

    /**
     * Puts a saved pool back, with its saved amounts, spot price, and indexed flag (architecture.md 7.10, ADR-024).
     * Returns false (nothing changes) if its address is known.
     */
    fun restore(pool: StoredPool): Boolean =
        lock.write {
            val key = RecordStore.Key.of(pool.address.toBytes())
            if (find(key) >= 0) return@write false
            val id = insert(PoolKeys(pool.address, pool.dex, pool.mintA, pool.mintB, pool.vaultA, pool.vaultB), key)
            writeAmounts(id, pool.amountA, pool.amountB, pool.amountsReadAt)
            if (pool.spotPrice != null) spotPrices[id] = pool.spotPrice
            setFlag(id, FLAG_INDEXED, pool.indexed)
            true
        }

    /** True when the address is in the registry. */
    fun contains(address: Pubkey): Boolean = lock.read { find(RecordStore.Key.of(address.toBytes())) >= 0 }

    /** The pool with this address, or `null`. */
    fun get(address: Pubkey): RegistryPool? =
        lock.read {
            val id = find(RecordStore.Key.of(address.toBytes()))
            if (id < 0) null else read(id)
        }

    /** Every pool that has [mint] as mint A or mint B. */
    fun poolsOfMint(mint: Pubkey): List<RegistryPool> =
        lock.read {
            val token = findToken(RecordStore.Key.of(mint.toBytes()))
            if (token < 0) return@read emptyList()
            val result = ArrayList<RegistryPool>()
            var link = tokenHeads[token]
            while (link != 0) {
                result.add(read((link - 1) shr 1))
                link = records.getInt((link - 1) shr 1, NEXT + 4 * ((link - 1) and 1))
            }
            result
        }

    /** The number of pools that have [mint] as mint A or mint B. */
    fun countOfMint(mint: Pubkey): Int =
        lock.read {
            val token = findToken(RecordStore.Key.of(mint.toBytes()))
            var n = 0
            var link = if (token < 0) 0 else tokenHeads[token]
            while (link != 0) {
                n++
                link = records.getInt((link - 1) shr 1, NEXT + 4 * ((link - 1) and 1))
            }
            n
        }

    /** The number of pools that have [mint] as mint A or mint B and belong to one of [dexes]. */
    internal fun countOfMintInDexes(
        mint: Pubkey,
        dexes: Set<String>,
    ): Int =
        lock.read {
            val token = findToken(RecordStore.Key.of(mint.toBytes()))
            if (token < 0) return@read 0
            val dexIds = dexes.mapNotNull { name -> dexNames.indexOf(name).takeIf { it >= 0 } }.toSet()
            if (dexIds.isEmpty()) return@read 0
            var n = 0
            var link = tokenHeads[token]
            while (link != 0) {
                val id = (link - 1) shr 1
                if (records.getByte(id, DEX).toInt() in dexIds) n++
                link = records.getInt(id, NEXT + 4 * ((link - 1) and 1))
            }
            n
        }

    /** Gives every pool to [consumer], one by one. */
    fun forEach(consumer: (RegistryPool) -> Unit) {
        lock.read {
            for (id in 0 until records.count) {
                if (hasFlag(id, FLAG_LIVE)) consumer(read(id))
            }
        }
    }

    /**
     * Gives every pool to [consumer] in a compact form, with no object made for the pool (the price book scans
     * 1.5 million pools with it). Token numbers are valid only inside [withTokens]. The consumer must not call a
     * changing method of the registry.
     */
    internal fun forEachCompact(consumer: CompactPoolConsumer) {
        lock.read {
            val hasSpot = spotPrices.isNotEmpty()
            for (id in 0 until records.count) {
                if (!hasFlag(id, FLAG_LIVE)) continue
                val flags = records.getByte(id, FLAGS).toInt()
                consumer.accept(
                    id,
                    records.getInt(id, MINT_A),
                    records.getInt(id, MINT_B),
                    if (flags and FLAG_AMOUNT_A != 0) records.getLong(id, AMOUNT_A) else NO_AMOUNT_BITS,
                    flags and FLAG_AMOUNT_A != 0,
                    if (flags and FLAG_AMOUNT_B != 0) records.getLong(id, AMOUNT_B) else NO_AMOUNT_BITS,
                    flags and FLAG_AMOUNT_B != 0,
                    if (hasSpot) spotPrices[id] else null,
                    flags and FLAG_INDEXED != 0,
                )
            }
        }
    }

    /** Runs [block] under the read lock, with the mint and the pool address of numbers that [forEachCompact] gave. */
    internal fun <T> withTokens(block: (TokenView) -> T): T =
        lock.read {
            block(
                object : TokenView {
                    override val tokenCount: Int get() = tokenKeys.count

                    override fun mint(token: Int): Pubkey = Pubkey.fromBytes(tokenKeys.getBytes(token, 0, Pubkey.LENGTH))

                    override fun tokenNumber(mint: Pubkey): Int = findToken(RecordStore.Key.of(mint.toBytes()))

                    override fun poolAddress(id: Int): Pubkey = Pubkey.fromBytes(records.getBytes(id, ADDRESS, Pubkey.LENGTH))
                },
            )
        }

    /** Removes the pool. Returns false when the address is not in the registry. */
    fun remove(address: Pubkey): Boolean =
        lock.write {
            val id = find(RecordStore.Key.of(address.toBytes()))
            if (id < 0) false else true.also { delete(id) }
        }

    /**
     * Marks the pool as waiting to be saved as new (architecture.md 7.10), with the note number [note]. A pool that
     * already waits keeps its first note number. Returns false when the address is not in the registry.
     */
    internal fun markUnsavedNew(
        address: Pubkey,
        note: Long,
    ): Boolean =
        lock.write {
            val id = find(RecordStore.Key.of(address.toBytes()))
            if (id < 0) {
                false
            } else {
                if (!hasFlag(id, FLAG_UNSAVED_NEW)) {
                    setFlag(id, FLAG_UNSAVED_NEW, true)
                    records.putLong(id, NOTE_AT, note)
                    unsavedNew++
                }
                true
            }
        }

    /**
     * True when a pool waits to be saved as new and was noted before [note] (architecture.md 7.10 rule 4). The scan
     * stops at the first such pool; it is only made when a state key waits.
     */
    internal fun hasUnsavedNewNotedBefore(note: Long): Boolean =
        lock.read {
            if (unsavedNew == 0) return@read false
            var id = 0
            while (id < records.count) {
                if (hasFlag(id, FLAG_LIVE) &&
                    hasFlag(id, FLAG_UNSAVED_NEW) &&
                    records.getLong(id, NOTE_AT) < note
                ) {
                    return@read true
                }
                id++
            }
            false
        }

    /** Drops the waiting mark of the pool, after its data is saved. Returns false when the pool has no mark. */
    internal fun clearUnsavedNew(address: Pubkey): Boolean =
        lock.write {
            val id = find(RecordStore.Key.of(address.toBytes()))
            if (id < 0 || !hasFlag(id, FLAG_UNSAVED_NEW)) {
                false
            } else {
                setFlag(id, FLAG_UNSAVED_NEW, false)
                unsavedNew--
                true
            }
        }

    /**
     * Gives up to [limit] live pools that wait to be saved as new, starting at record [fromId]. Records below
     * [fromId] are not examined, so one pass of the saver never builds or reads the whole registry at once.
     */
    internal fun nextUnsavedNew(
        fromId: Int,
        limit: Int,
    ): UnsavedNewBatch =
        lock.read {
            val pools = ArrayList<RegistryPool>(minOf(limit, unsavedNew))
            var id = fromId
            while (id < records.count && pools.size < limit) {
                if (hasFlag(id, FLAG_LIVE) && hasFlag(id, FLAG_UNSAVED_NEW)) pools.add(read(id))
                id++
            }
            UnsavedNewBatch(id, pools)
        }

    /**
     * Gives up to [limit] live pools, starting at record [fromId], that have one of [mints] as mint A or mint B.
     * Records below [fromId] are not examined, so a scan never builds a list of the whole registry. [PoolPage.nextId]
     * is the record number after the last one examined; it does not move past the end of the registry.
     */
    internal fun nextPoolsWithAnyToken(
        fromId: Int,
        limit: Int,
        mints: Set<Pubkey>,
    ): PoolPage =
        lock.read {
            if (mints.isEmpty() || limit <= 0) return@read PoolPage(fromId, emptyList())
            val tokens = HashSet<Int>()
            for (mint in mints) {
                val token = findToken(RecordStore.Key.of(mint.toBytes()))
                if (token >= 0) tokens.add(token)
            }
            if (tokens.isEmpty()) return@read PoolPage(records.count, emptyList())
            val pools = ArrayList<RegistryPool>(minOf(limit, INITIAL_PAGE_SIZE))
            var id = fromId
            while (id < records.count && pools.size < limit) {
                if (hasFlag(id, FLAG_LIVE) && (records.getInt(id, MINT_A) in tokens || records.getInt(id, MINT_B) in tokens)) {
                    pools.add(read(id))
                }
                id++
            }
            PoolPage(id, pools)
        }

    /**
     * Sets the last read amount of one vault of a pool and the read time; the other vault keeps its amount. Returns
     * true when the pool is in the registry and its amount changed (also from no amount to an amount).
     */
    fun updateVaultAmount(
        address: Pubkey,
        sideA: Boolean,
        amount: BigInteger?,
        readAt: Instant?,
    ): Boolean =
        lock.write {
            val id = find(RecordStore.Key.of(address.toBytes()))
            if (id < 0) return@write false
            val old =
                if (sideA) {
                    if (hasFlag(id, FLAG_AMOUNT_A)) fromUnsignedLong(records.getLong(id, AMOUNT_A)) else null
                } else {
                    if (hasFlag(id, FLAG_AMOUNT_B)) fromUnsignedLong(records.getLong(id, AMOUNT_B)) else null
                }
            if (sideA) {
                setFlag(id, FLAG_AMOUNT_A, amount != null)
                records.putLong(id, AMOUNT_A, amount?.let(::toUnsignedLong) ?: 0)
            } else {
                setFlag(id, FLAG_AMOUNT_B, amount != null)
                records.putLong(id, AMOUNT_B, amount?.let(::toUnsignedLong) ?: 0)
            }
            writeReadAt(id, readAt)
            old != amount
        }

    /** Sets the last read amounts and the read time of a pool. Returns false when the pool is not in the registry. */
    fun setAmounts(
        address: Pubkey,
        amountA: BigInteger?,
        amountB: BigInteger?,
        readAt: Instant?,
    ): Boolean =
        lock.write {
            val id = find(RecordStore.Key.of(address.toBytes()))
            if (id < 0) false else true.also { writeAmounts(id, amountA, amountB, readAt) }
        }

    /** Sets the indexed flag of a pool. Returns false when the pool is not in the registry. */
    fun setIndexed(
        address: Pubkey,
        indexed: Boolean,
    ): Boolean =
        lock.write {
            val id = find(RecordStore.Key.of(address.toBytes()))
            if (id < 0) false else true.also { setFlag(id, FLAG_INDEXED, indexed) }
        }

    /** Sets, or with `null` clears, the spot price of a pool. Returns false when the pool is not in the registry. */
    fun setSpotPrice(
        address: Pubkey,
        price: PriceFraction?,
    ): Boolean =
        lock.write {
            val id = find(RecordStore.Key.of(address.toBytes()))
            if (id < 0) {
                false
            } else {
                if (price == null) spotPrices.remove(id) else spotPrices[id] = price
                true
            }
        }

    /** Begins a scan round. Every pool counts as not seen until a scan sees it, or [add] adds it. */
    fun startRound() {
        lock.write {
            generation = generation % MAX_GENERATION + 1
            for (id in 0 until records.count) {
                if (hasFlag(id, FLAG_LIVE) && (records.getByte(id, MARK).toInt() and 0xFF) == generation) records.putByte(id, MARK, 0)
            }
        }
    }

    /** Forgets what the current round saw of the pools of [dex]: a scan of this DEX starts again. */
    fun forgetSeen(dex: String) {
        lock.write {
            val dexId = dexNames.indexOf(dex)
            if (dexId < 0) return@write
            for (id in 0 until records.count) {
                if (hasFlag(id, FLAG_LIVE) &&
                    records.getByte(id, DEX).toInt() == dexId &&
                    (records.getByte(id, MARK).toInt() and 0xFF) == generation
                ) {
                    records.putByte(id, MARK, 0)
                }
            }
        }
    }

    /** Removes every pool that the current round did not see, and gives their addresses. */
    fun removeUnseen(): List<Pubkey> =
        lock.write {
            val removed = ArrayList<Pubkey>()
            for (id in 0 until records.count) {
                if (hasFlag(id, FLAG_LIVE) && (records.getByte(id, MARK).toInt() and 0xFF) != generation) {
                    removed.add(Pubkey.fromBytes(records.getBytes(id, ADDRESS, Pubkey.LENGTH)))
                    delete(id)
                }
            }
            removed
        }

    /** The memory of the data structures, in bytes (records, token table, and hash tables). */
    fun estimatedBytes(): Long =
        lock.read {
            records.allocatedBytes() + tokenKeys.allocatedBytes() +
                (addressTable.size + tokenTable.size + tokenHeads.size).toLong() * Int.SIZE_BYTES
        }

    private fun insert(
        keys: PoolKeys,
        key: RecordStore.Key,
    ): Int {
        val id = allocateRecord()
        records.putBytes(id, ADDRESS, keys.address.toBytes())
        records.putBytes(id, VAULT_A, keys.vaultA.toBytes())
        records.putBytes(id, VAULT_B, keys.vaultB.toBytes())
        val tokenA = tokenOf(keys.mintA)
        val tokenB = tokenOf(keys.mintB)
        records.putInt(id, MINT_A, tokenA)
        records.putInt(id, MINT_B, tokenB)
        records.putByte(id, DEX, dexIdOf(keys.dex).toByte())
        records.putByte(id, MARK, generation.toByte())
        records.putByte(id, FLAGS, FLAG_LIVE.toByte())
        linkToken(id, 0, tokenA)
        if (tokenB != tokenA) linkToken(id, 1, tokenB)
        if ((liveCount + 1) * 2 > addressTable.size) growAddressTable()
        place(addressTable, id, key.hash)
        liveCount++
        return id
    }

    private fun allocateRecord(): Int {
        if (freeHead != 0) {
            val id = freeHead - 1
            freeHead = records.getInt(id, NEXT)
            records.clear(id)
            return id
        }
        return records.allocate()
    }

    private fun delete(id: Int) {
        val key = RecordStore.Key.of(records.getBytes(id, ADDRESS, Pubkey.LENGTH))
        removeFromTable(key.hash, id)
        unlinkToken(id, 0)
        if (records.getInt(id, MINT_B) != records.getInt(id, MINT_A)) unlinkToken(id, 1)
        spotPrices.remove(id)
        if (hasFlag(id, FLAG_UNSAVED_NEW)) unsavedNew--
        records.clear(id)
        records.putInt(id, NEXT, freeHead)
        freeHead = id + 1
        liveCount--
    }

    private fun dexIdOf(dex: String): Int {
        val known = dexNames.indexOf(dex)
        if (known >= 0) return known
        check(dexNames.size < MAX_DEXES) { "The registry holds at most $MAX_DEXES DEXes." }
        dexNames.add(dex)
        return dexNames.size - 1
    }

    private fun tokenOf(mint: Pubkey): Int {
        val key = RecordStore.Key.of(mint.toBytes())
        val found = findToken(key)
        if (found >= 0) return found
        val id = tokenKeys.allocate()
        tokenKeys.putBytes(id, 0, mint.toBytes())
        if (tokenHeads.size <= id) tokenHeads = tokenHeads.copyOf(maxOf(id + 1, tokenHeads.size * 2))
        if ((id + 1) * 2 > tokenTable.size) growTokenTable()
        place(tokenTable, id, key.hash)
        return id
    }

    private fun findToken(key: RecordStore.Key): Int {
        val mask = tokenTable.size - 1
        var slot = key.hash and mask
        while (tokenTable[slot] != 0) {
            val id = tokenTable[slot] - 1
            if (tokenKeys.equalsKey(id, 0, key)) return id
            slot = (slot + 1) and mask
        }
        return -1
    }

    private fun find(key: RecordStore.Key): Int {
        val mask = addressTable.size - 1
        var slot = key.hash and mask
        while (addressTable[slot] != 0) {
            val id = addressTable[slot] - 1
            if (records.equalsKey(id, ADDRESS, key)) return id
            slot = (slot + 1) and mask
        }
        return -1
    }

    private fun place(
        table: IntArray,
        id: Int,
        hash: Int,
    ) {
        val mask = table.size - 1
        var slot = hash and mask
        while (table[slot] != 0) slot = (slot + 1) and mask
        table[slot] = id + 1
    }

    private fun growAddressTable() {
        val bigger = IntArray(addressTable.size * 2)
        for (entry in addressTable) {
            if (entry != 0) place(bigger, entry - 1, records.hashKey(entry - 1, ADDRESS))
        }
        addressTable = bigger
    }

    private fun growTokenTable() {
        val bigger = IntArray(tokenTable.size * 2)
        for (entry in tokenTable) {
            if (entry != 0) place(bigger, entry - 1, tokenKeys.hashKey(entry - 1, 0))
        }
        tokenTable = bigger
    }

    /** Removes the record from the address table, and moves later entries back so that no gap breaks a probe. */
    private fun removeFromTable(
        hash: Int,
        id: Int,
    ) {
        val mask = addressTable.size - 1
        var hole = hash and mask
        while (addressTable[hole] != id + 1) hole = (hole + 1) and mask
        var next = hole
        while (true) {
            next = (next + 1) and mask
            val entry = addressTable[next]
            if (entry == 0) break
            val ideal = records.hashKey(entry - 1, ADDRESS) and mask
            val inReach = if (hole <= next) ideal in (hole + 1)..next else ideal > hole || ideal <= next
            if (!inReach) {
                addressTable[hole] = entry
                hole = next
            }
        }
        addressTable[hole] = 0
    }

    private fun linkToken(
        id: Int,
        slot: Int,
        token: Int,
    ) {
        val link = id * 2 + slot + 1
        val head = tokenHeads[token]
        records.putInt(id, NEXT + 4 * slot, head)
        records.putInt(id, PREV + 4 * slot, 0)
        if (head != 0) records.putInt((head - 1) shr 1, PREV + 4 * ((head - 1) and 1), link)
        tokenHeads[token] = link
    }

    private fun unlinkToken(
        id: Int,
        slot: Int,
    ) {
        val next = records.getInt(id, NEXT + 4 * slot)
        val prev = records.getInt(id, PREV + 4 * slot)
        if (next != 0) records.putInt((next - 1) shr 1, PREV + 4 * ((next - 1) and 1), prev)
        if (prev != 0) {
            records.putInt((prev - 1) shr 1, NEXT + 4 * ((prev - 1) and 1), next)
        } else {
            tokenHeads[records.getInt(id, MINT_A + 4 * slot)] = next
        }
    }

    private fun hasFlag(
        id: Int,
        flag: Int,
    ): Boolean = records.getByte(id, FLAGS).toInt() and flag != 0

    private fun setFlag(
        id: Int,
        flag: Int,
        on: Boolean,
    ) {
        val old = records.getByte(id, FLAGS).toInt()
        records.putByte(id, FLAGS, (if (on) old or flag else old and flag.inv()).toByte())
    }

    private fun writeAmounts(
        id: Int,
        amountA: BigInteger?,
        amountB: BigInteger?,
        readAt: Instant?,
    ) {
        setFlag(id, FLAG_AMOUNT_A, amountA != null)
        setFlag(id, FLAG_AMOUNT_B, amountB != null)
        records.putLong(id, AMOUNT_A, amountA?.let(::toUnsignedLong) ?: 0)
        records.putLong(id, AMOUNT_B, amountB?.let(::toUnsignedLong) ?: 0)
        writeReadAt(id, readAt)
    }

    private fun writeReadAt(
        id: Int,
        readAt: Instant?,
    ) {
        setFlag(id, FLAG_READ_AT, readAt != null)
        records.putLong(id, READ_AT, readAt?.let { it.epochSecond * MICROS + it.nano / NANOS_PER_MICRO } ?: 0)
    }

    private fun toUnsignedLong(value: BigInteger): Long {
        require(value.signum() >= 0 && value.bitLength() <= Long.SIZE_BYTES * 8) { "A vault amount must fit in 64 bits, not $value." }
        return value.toLong()
    }

    private fun fromUnsignedLong(value: Long): BigInteger =
        if (value >= 0) BigInteger.valueOf(value) else BigInteger.valueOf(value).add(TWO_POW_64)

    private fun read(id: Int): RegistryPool {
        fun mint(offset: Int) = Pubkey.fromBytes(tokenKeys.getBytes(records.getInt(id, offset), 0, Pubkey.LENGTH))

        fun key(offset: Int) = Pubkey.fromBytes(records.getBytes(id, offset, Pubkey.LENGTH))
        val micros = records.getLong(id, READ_AT)
        return RegistryPool(
            address = key(ADDRESS),
            dex = dexNames[records.getByte(id, DEX).toInt()],
            mintA = mint(MINT_A),
            mintB = mint(MINT_B),
            vaultA = key(VAULT_A),
            vaultB = key(VAULT_B),
            amountA = if (hasFlag(id, FLAG_AMOUNT_A)) fromUnsignedLong(records.getLong(id, AMOUNT_A)) else null,
            amountB = if (hasFlag(id, FLAG_AMOUNT_B)) fromUnsignedLong(records.getLong(id, AMOUNT_B)) else null,
            amountsReadAt =
                if (hasFlag(id, FLAG_READ_AT)) {
                    Instant.ofEpochSecond(Math.floorDiv(micros, MICROS), Math.floorMod(micros, MICROS) * NANOS_PER_MICRO)
                } else {
                    null
                },
            spotPrice = spotPrices[id],
            indexed = hasFlag(id, FLAG_INDEXED),
        )
    }

    private companion object {
        // Record layout, in bytes.
        const val ADDRESS = 0
        const val VAULT_A = 32
        const val VAULT_B = 64
        const val MINT_A = 96 // token number
        const val MINT_B = 100
        const val NEXT = 104 // next pool of the same token: two ints (slot A, slot B); 0 = none; link = record * 2 + slot + 1
        const val PREV = 112 // the same, backwards
        const val AMOUNT_A = 120
        const val AMOUNT_B = 128
        const val READ_AT = 136 // microseconds since the epoch
        const val DEX = 144
        const val FLAGS = 145
        const val MARK = 146 // the round that last saw the pool
        const val NOTE_AT = 148 // the saver's note number of the "waiting to be saved as new" mark
        const val RECORD_SIZE = 156

        const val FLAG_LIVE = 1
        const val FLAG_INDEXED = 2
        const val FLAG_AMOUNT_A = 4
        const val FLAG_AMOUNT_B = 8
        const val FLAG_READ_AT = 16
        const val FLAG_UNSAVED_NEW = 32

        const val NO_AMOUNT_BITS = 0L
        const val MAX_GENERATION = 250
        const val MAX_DEXES = 127
        const val INITIAL_TABLE_SIZE = 1024
        const val INITIAL_TOKEN_HEADS = 256
        const val INITIAL_PAGE_SIZE = 1024
        const val MICROS = 1_000_000L
        const val NANOS_PER_MICRO = 1_000L
        val TWO_POW_64: BigInteger = BigInteger.ONE.shiftLeft(64)
    }
}
