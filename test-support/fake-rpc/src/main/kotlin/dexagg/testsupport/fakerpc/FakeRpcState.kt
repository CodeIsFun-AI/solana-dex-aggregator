package dexagg.testsupport.fakerpc

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.AtomicLong

/** Everything a fake server holds. Safe for many threads. */
internal class FakeRpcState(
    snapshot: Snapshot,
) {
    val epoch: Long = snapshot.epoch
    private val currentSlot = AtomicLong(snapshot.slot)
    private val accountsByPubkey = ConcurrentSkipListMap<String, FakeAccount>()
    private val requestCounts = ConcurrentHashMap<String, AtomicLong>()

    @Volatile
    var mode: FakeRpcMode = FakeRpcMode.UP

    @Volatile
    var refusals: Refusals = Refusals.NONE

    init {
        snapshot.accounts.forEach(::putAccount)
    }

    /** Called after every put account and every slot change; the stream sets them. */
    @Volatile
    var accountListener: ((FakeAccount) -> Unit)? = null

    @Volatile
    var slotListener: ((Long) -> Unit)? = null

    var slot: Long
        get() = currentSlot.get()
        set(value) {
            require(value >= 0) { "Slot must be 0 or more." }
            currentSlot.set(value)
            slotListener?.invoke(value)
        }

    /** Adds 1 to the slot (a slot tick) and returns the new slot. */
    fun advanceSlot(): Long {
        val value = currentSlot.incrementAndGet()
        slotListener?.invoke(value)
        return value
    }

    fun putAccount(account: FakeAccount) {
        accountsByPubkey[account.pubkey] = account
        accountListener?.invoke(account)
    }

    fun removeAccount(pubkey: String): Boolean = accountsByPubkey.remove(pubkey) != null

    fun account(pubkey: String): FakeAccount? = accountsByPubkey[pubkey]

    /** All accounts, ordered by pubkey. */
    fun accounts(): Collection<FakeAccount> = accountsByPubkey.values

    fun countRequest(method: String) {
        requestCounts.computeIfAbsent(method) { AtomicLong() }.incrementAndGet()
    }

    fun requestCounts(): Map<String, Long> =
        requestCounts.entries
            .associate { it.key to it.value.get() }
            .filterValues { it > 0 }
            .toSortedMap()

    fun requestCount(method: String): Long = requestCounts[method]?.get() ?: 0

    fun resetRequestCounts() {
        requestCounts.clear()
    }
}
