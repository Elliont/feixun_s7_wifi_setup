package com.jiucai.provision

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BleWorkflowTest {
    private val request = ProvisionRequest(ScaleModel.S9, "wifi", "", "password", "192.168.1.10", 30101)
    private val endpoint = ServerEndpoint(request.host, request.port)

    private class FakeLink : BleLink {
        val sent = mutableListOf<ByteArray>()
        val queues = (0..18).associateWith { Channel<BleCodec.Frame>(32) }
        var onSend: (Int, ByteArray) -> Unit = { _, _ -> }
        fun reply(opcode: Int, vararg bytes: Int) { queues.getValue(opcode).trySend(BleCodec.Frame(opcode, bytes.map(Int::toByte).toByteArray())) }
        override fun clear(vararg opcodes: Int) { opcodes.forEach { while (queues.getValue(it).tryReceive().isSuccess) { } } }
        override suspend fun send(bytes: ByteArray) { sent.add(bytes); onSend(bytes[2].toInt() and 255, bytes) }
        override suspend fun receive(timeoutMs: Long, vararg opcodes: Int): BleCodec.Frame? = withTimeoutOrNull(timeoutMs) {
            select { opcodes.forEach { opcode -> queues.getValue(opcode).onReceive { it } } }
        }
        fun respondNormally(serverResult: Boolean = true) {
            onSend = { opcode, _ ->
                when (opcode) {
                    13 -> reply(13, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66)
                    2 -> { reply(14, 0); reply(2, 0) } // 早于密码 ACK 的 Wi-Fi 结果必须保留
                    11 -> { reply(11, 0); if (serverResult) reply(12, 0) }
                    else -> reply(opcode, 0)
                }
            }
        }
    }

    private suspend fun run(link: FakeLink, req: ProvisionRequest = request): ProvisionResult =
        BleWorkflow(link, BleCodec("66:25:A3:A8:54:83")).configure(req, endpoint, {}, {})

    @Test fun fullSequenceWaitsForWifiAndServerResults() = runTest {
        val link = FakeLink().apply { respondNormally() }
        val result = run(link)
        assertEquals("11:22:33:44:55:66", result.mac)
        assertEquals(listOf(13, 10, 1, 2, 11), link.sent.map { it[2].toInt() })
        assertEquals(endpoint.toString(), result.endpoint)
    }

    @Test fun addressAckAloneDoesNotReportSuccess() = runTest {
        val link = FakeLink().apply { respondNormally(false) }
        try { run(link); fail("address ACK is not server connection success") }
        catch (e: ProvisionException) { assertEquals(80, e.code) }
        assertEquals(10_000, currentTime)
        assertEquals(1, link.sent.count { it[2].toInt() == 11 })
    }

    @Test fun serverAddressRetriesAtTwoAndFourSeconds() = runTest {
        val link = FakeLink().apply { respondNormally() }
        val normal = link.onSend
        val times = mutableListOf<Long>()
        link.onSend = { opcode, frame ->
            if (opcode == 11) times.add(currentTime) else normal(opcode, frame)
        }
        try { run(link); fail("must time out") } catch (e: ProvisionException) { assertEquals(80, e.code) }
        assertEquals(listOf(0L, 2_000L, 4_000L), times)
    }

    @Test fun wifiFailurePreventsSendingServerAddress() = runTest {
        val link = FakeLink().apply { respondNormally() }
        val normal = link.onSend
        link.onSend = { opcode, frame ->
            if (opcode == 2) { link.reply(2, 0); link.reply(14, 16, 33) } else normal(opcode, frame)
        }
        try { run(link); fail("must reject failed Wi-Fi") } catch (e: ProvisionException) { assertEquals(33, e.code) }
        assertFalse(link.sent.any { it[2].toInt() == 11 })
    }

    @Test fun opcode12CannotSubstituteForWifiResult14() = runTest {
        val link = FakeLink().apply { respondNormally() }
        val normal = link.onSend
        link.onSend = { opcode, frame ->
            if (opcode == 2) { link.reply(2, 0); link.reply(12, 0) } else normal(opcode, frame)
        }
        try { run(link); fail("wrong opcode") } catch (e: ProvisionException) { assertEquals(48, e.code) }
    }

    @Test fun serverFailureMapsReasonAndDoesNotSucceed() = runTest {
        val link = FakeLink().apply { respondNormally() }
        val normal = link.onSend
        link.onSend = { opcode, frame ->
            if (opcode == 11) { link.reply(11, 0); link.reply(12, 16, 1) } else normal(opcode, frame)
        }
        try { run(link); fail("must reject server failure") } catch (e: ProvisionException) { assertEquals(65, e.code) }
    }

    @Test fun missingCommandAckRetriesThreeTimes() = runTest {
        val link = FakeLink().apply { respondNormally() }
        val normal = link.onSend
        link.onSend = { opcode, frame -> if (opcode != 10) normal(opcode, frame) }
        try { run(link); fail("must time out") } catch (e: ProvisionException) { assertEquals(19, e.code) }
        assertEquals(3, link.sent.count { it[2].toInt() == 10 })
        assertFalse(link.sent.any { it[2].toInt() == 1 })
    }

    @Test fun cancellationStopsBeforeAnyMoreWrites() = runTest {
        val link = FakeLink().apply { respondNormally() }
        val normal = link.onSend
        link.onSend = { opcode, frame -> if (opcode != 2) normal(opcode, frame) }
        val task = launch { run(link) }
        runCurrent()
        val count = link.sent.size
        task.cancelAndJoin()
        advanceUntilIdle()
        assertEquals(count, link.sent.size)
        assertTrue(task.isCancelled)
    }

    @Test fun h10UsesSameSequenceWithItsOwnSelectedModel() = runTest {
        val link = FakeLink().apply { respondNormally() }
        assertEquals(ScaleModel.H10, run(link, request.copy(model = ScaleModel.H10)).model)
    }
}
