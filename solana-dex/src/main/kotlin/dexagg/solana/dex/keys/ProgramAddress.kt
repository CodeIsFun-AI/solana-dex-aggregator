package dexagg.solana.dex.keys

import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.security.MessageDigest

/** A program derived address (PDA) and the bump that made it. */
data class ProgramAddress(
    val address: Pubkey,
    val bump: Int,
)

/** Thrown when the seeds of a program address break a Solana rule, or no bump gives an address. */
class InvalidSeedsException(
    message: String,
) : RuntimeException(message)

/** The most seeds of one program address, the bump included (Solana rule). */
private const val MAX_SEEDS = 16

/** The longest seed, in bytes (Solana rule). */
private const val MAX_SEED_LENGTH = 32

private const val MAX_BUMP = 255
private val PDA_MARKER = "ProgramDerivedAddress".toByteArray(Charsets.US_ASCII)

/**
 * Finds the program derived address of [seeds] and [programId] by the standard Solana rule (architecture.md 6.1).
 *
 * It tries bump 255 down to 0, hashes `seeds + [bump] + programId + "ProgramDerivedAddress"` with SHA-256, and
 * takes the first hash that is not a valid Ed25519 point. At most 15 seeds of at most 32 bytes each are allowed.
 */
fun findProgramAddress(
    seeds: List<ByteArray>,
    programId: Pubkey,
): ProgramAddress {
    if (seeds.size >= MAX_SEEDS) {
        throw InvalidSeedsException("A program address takes at most ${MAX_SEEDS - 1} seeds and a bump, not ${seeds.size} seeds.")
    }
    seeds.forEachIndexed { index, seed ->
        if (seed.size > MAX_SEED_LENGTH) {
            throw InvalidSeedsException("Seed $index has ${seed.size} bytes; at most $MAX_SEED_LENGTH are allowed.")
        }
    }
    val programBytes = programId.toBytes()
    for (bump in MAX_BUMP downTo 0) {
        val digest = MessageDigest.getInstance("SHA-256")
        seeds.forEach { digest.update(it) }
        digest.update(bump.toByte())
        digest.update(programBytes)
        digest.update(PDA_MARKER)
        val hash = digest.digest()
        if (!isOnEd25519Curve(hash)) {
            return ProgramAddress(Pubkey.fromBytes(hash), bump)
        }
    }
    throw InvalidSeedsException("No bump from $MAX_BUMP to 0 gives a program address for program $programId.")
}

/** True if [bytes] decode to a point on the Ed25519 curve (BouncyCastle point check). */
internal fun isOnEd25519Curve(bytes: ByteArray): Boolean = Ed25519.validatePublicKeyPartial(bytes, 0)
