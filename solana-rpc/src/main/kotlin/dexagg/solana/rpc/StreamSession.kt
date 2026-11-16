package dexagg.solana.rpc

import java.time.Instant

/** One `programSubscribe` of a session: the [programId] (base58) and the account [filters] (architecture.md 4.5). */
data class ProgramSubscription(
    val programId: String,
    val filters: List<AccountFilter> = emptyList(),
) {
    init {
        require(programId.isNotBlank()) { "Program address of a subscription must not be empty." }
    }
}

/** Why a stream session ended (architecture.md 4.5). */
enum class StreamClosedReason {
    /** The server closed the connection. */
    SERVER_CLOSED,

    /** The connection broke, or a message could not be sent. */
    ERROR,

    /** The connection could not be opened (for example the handshake was refused). */
    REFUSED,

    /** The owner of the session called `close()`. */
    CLOSED_BY_CLIENT,
}

/** An event of a stream session (architecture.md 4.5). Events come in the order received. */
sealed interface StreamEvent {
    /** The server confirmed one subscription. [target] is the program address, or [SLOT_TARGET] for the slot subscription. */
    data class Subscribed(
        val target: String,
    ) : StreamEvent {
        companion object {
            /** The [target] of the `slotSubscribe` confirmation. */
            const val SLOT_TARGET = "slot"
        }
    }

    /** An account of [programId] changed at [slot]. [account] is in the form of architecture.md 4.1. */
    class AccountChanged(
        val providerName: String,
        val programId: String,
        val address: String,
        val slot: Long,
        val account: Account,
        val receivedAt: Instant,
    ) : StreamEvent {
        override fun toString(): String = "AccountChanged(provider=$providerName, program=$programId, address=$address, slot=$slot)"
    }

    /** The provider reported [slot]. */
    data class Slot(
        val providerName: String,
        val slot: Long,
        val receivedAt: Instant,
    ) : StreamEvent

    /** The session ended. Sent once, at the end. [detail] is a short text without the `ws-url`, or `null`. */
    data class Closed(
        val providerName: String,
        val reason: StreamClosedReason,
        val detail: String? = null,
    ) : StreamEvent
}

/**
 * Receives the events of a [StreamSession]. It is called one event at a time, in the order received, never inside
 * another call for the same session (architecture.md 4.5).
 *
 * A listener call may still run after `close()` returned, and only `Closed` can come after `close()`. The listener
 * may call `close()` itself: that call returns at once and `Closed` comes after the listener call ends.
 */
fun interface StreamListener {
    fun onEvent(event: StreamEvent)
}

/**
 * The pool change stream of one provider (architecture.md 4.5, 4.6, ADR-010). A session is opened once and never
 * opened again: when it ends or stops being live, the stream pool makes a new one.
 */
interface StreamSession : AutoCloseable {
    /** The provider name from the settings. */
    val providerName: String

    /**
     * Connects and sends one `programSubscribe` per given program and one `slotSubscribe`. Returns at once; the
     * result comes as events. Calling it a second time fails.
     */
    fun open(
        subscriptions: List<ProgramSubscription>,
        listener: StreamListener,
    )

    /**
     * True at [now] when every subscription is confirmed, the last slot came at most `stream-silence-limit` before
     * [now], the session has not sent `Closed`, and `close()` was not called (architecture.md 4.6).
     */
    fun isLive(now: Instant): Boolean

    /** The time the session became live, or `null` when it was never live. It stays set after the session stops being live. */
    val liveSince: Instant?

    /**
     * Closes the connection. It returns at once and never waits for the listener (architecture.md 4.5): it may be
     * called from any thread, from inside the listener, and while the caller holds its own locks. If the session has
     * not sent `Closed` yet, `Closed` with reason `CLOSED_BY_CLIENT` comes once, as the last event, after the listener
     * call that is running now ends. After it returns, [isLive] is false and no new event starts except `Closed`.
     */
    override fun close()
}
