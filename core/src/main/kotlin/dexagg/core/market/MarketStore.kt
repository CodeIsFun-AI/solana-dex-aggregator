package dexagg.core.market

import java.util.concurrent.atomic.AtomicReference

/**
 * Holds the current market snapshot (architecture.md 5.3). Safe to use from many threads.
 *
 * It starts with [MarketSnapshot.EMPTY]. Readers always see a whole snapshot.
 */
class MarketStore {
    private val snapshot = AtomicReference(MarketSnapshot.EMPTY)

    /** The snapshot now. */
    fun current(): MarketSnapshot = snapshot.get()

    /** Replaces the snapshot as a whole. Only the indexer publishes; tests may publish their own snapshots. */
    fun publish(newSnapshot: MarketSnapshot) {
        snapshot.set(newSnapshot)
    }
}
