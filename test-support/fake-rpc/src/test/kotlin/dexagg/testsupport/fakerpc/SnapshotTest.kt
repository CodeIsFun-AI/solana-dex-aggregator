package dexagg.testsupport.fakerpc

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SnapshotTest {
    @Test
    fun `loads slot, epoch, and accounts from a snapshot file`() {
        val path = Path.of(javaClass.getResource("/snapshots/example-snapshot.json")!!.toURI())

        val snapshot = Snapshot.load(path)

        assertEquals(250_000_000, snapshot.slot)
        assertEquals(578, snapshot.epoch)
        assertEquals(2, snapshot.accounts.size)
        val first = snapshot.accounts[0]
        assertEquals("4cSM2e6rvbGQUFiJbqytoVMi5GgghSMr8LwVrT9VPSPo", first.pubkey)
        assertEquals("11111111111111111111111111111111", first.owner)
        assertEquals(1_000_000, first.lamports)
        assertEquals(false, first.executable)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), first.data)
        assertTrue(snapshot.accounts[1].executable)
        assertContentEquals(ByteArray(0), snapshot.accounts[1].data)
    }

    @Test
    fun `a snapshot without accounts has none`() {
        assertEquals(emptyList(), Snapshot.parse("""{"slot": 1, "epoch": 0}""").accounts)
    }

    @Test
    fun `the server starts with the snapshot slot and accounts`() {
        val snapshot = Snapshot.load(Path.of(javaClass.getResource("/snapshots/example-snapshot.json")!!.toURI()))
        FakeRpcServer.start(snapshot).use { server ->
            assertEquals(250_000_000, server.slot)
            val reply = TestHttp(server.url).rpc("getAccountInfo", listOf("4cSM2e6rvbGQUFiJbqytoVMi5GgghSMr8LwVrT9VPSPo"))
            assertEquals("AQIDBA==", reply.json["result"]["value"]["data"][0].stringValue())
        }
    }

    @Test
    fun `bad snapshots are refused with a message`() {
        val account = """"pubkey": "11111111111111111111111111111111", "owner": "11111111111111111111111111111111""""
        val bad =
            listOf(
                "not json",
                "[]",
                """{"epoch": 1}""",
                """{"slot": -1, "epoch": 1}""",
                """{"slot": 1}""",
                """{"slot": 1, "epoch": 1, "accounts": {}}""",
                """{"slot": 1, "epoch": 1, "accounts": [{$account, "lamports": 1, "executable": false, "data": "%%"}]}""",
                """{"slot": 1, "epoch": 1, "accounts": [{$account, "lamports": -1, "executable": false, "data": ""}]}""",
                """{"slot": 1, "epoch": 1, "accounts": [{$account, "lamports": 1, "executable": "no", "data": ""}]}""",
                """{"slot": 1, "epoch": 1, "accounts": [{$account, "lamports": 1, "executable": false}]}""",
                """{"slot": 1, "epoch": 1, "accounts": [{"pubkey": "short", "owner": "11111111111111111111111111111111", "lamports": 1, "executable": false, "data": ""}]}""",
            )
        for (json in bad) {
            val error = assertFailsWith<IllegalArgumentException>(json) { Snapshot.parse(json) }
            assertTrue(!error.message.isNullOrBlank(), json)
        }
    }
}
