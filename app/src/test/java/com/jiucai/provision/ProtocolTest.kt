package com.jiucai.provision

import com.espressif.iot.esptouch.protocol.DatumCode
import com.espressif.iot.esptouch.task.EsptouchTaskParameter
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.util.Base64

class ProtocolTest {
    private fun hex(value: String) = value.filterNot(Char::isWhitespace).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val incoming = hex("00 FF 55 55 55 55 55 54 55 55 55 54 44 77 66 11 00 33 55 55 55 55 55 55 55 55 55 45 55 55 49 F6")

    @Test fun udpReplyMatchesKnownPacket() {
        val expected = hex("00 FF 55 65 55 55 55 54 55 55 55 54 55 55 55 55 55 55 44 77 66 11 00 33 55 55 15 45 95 FD 54 5F 4A C5 55 55 55 55 55 55 55 55 55 55 55 55 34 90")
        assertArrayEquals(expected, ProvisionProtocol.buildServerReply("11:22:33:44:55:66", "192.168.1.10", 8080))
    }

    @Test fun udpParsesAndRejectsDamagedOrOversizedFrames() {
        val packet = ProvisionProtocol.parseIncoming(incoming)!!
        assertEquals("11:22:33:44:55:66", packet.mac)
        assertEquals(0x10, packet.type)
        for (index in listOf(0, 4, 12, 27, 30)) {
            val damaged = incoming.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertNull(ProvisionProtocol.parseIncoming(damaged))
        }
        assertNull(ProvisionProtocol.parseIncoming(incoming + byteArrayOf(0)))
        assertNull(ProvisionProtocol.parseIncoming(incoming.copyOf(31)))
    }

    @Test fun udpCompletionRequiresMatchingDeviceModelAndPriorSend() {
        val first = ProvisionProtocol.parseIncoming(incoming)!!
        val ack = first.copy(type = 0x20)
        val session = UdpHandshake(ScaleModel.S7)
        assertEquals(UdpHandshake.Action.IGNORE, session.accept(ack, "192.168.1.2"))
        assertEquals(UdpHandshake.Action.IGNORE, session.accept(first.copy(productCode = hex("0000000100000003")), "192.168.1.2"))
        assertEquals(UdpHandshake.Action.SEND_ADDRESS, session.accept(first, "192.168.1.2"))
        assertEquals(UdpHandshake.Action.IGNORE, session.accept(ack, "192.168.1.2"))
        session.markAddressSent()
        assertEquals(UdpHandshake.Action.IGNORE, session.accept(ack, "192.168.1.3"))
        assertEquals(UdpHandshake.Action.IGNORE, session.accept(ack.copy(mac = "11:22:33:44:55:77"), "192.168.1.2"))
        assertEquals(UdpHandshake.Action.CONFIRMED, session.accept(ack, "192.168.1.2"))
        assertEquals(UdpHandshake.Action.IGNORE, UdpHandshake(ScaleModel.S7).accept(ack, "192.168.1.2"))
    }

    @Test fun s7peUsesItsOwnHandshakeProductButOriginalFixedReplyHeader() {
        val frame = ProvisionProtocol.parseIncoming(incoming)!!.copy(productCode = hex("0000000100000003"))
        val session = UdpHandshake(ScaleModel.S7PE)
        assertEquals(UdpHandshake.Action.SEND_ADDRESS, session.accept(frame, "192.168.1.2"))
        val reply = ProvisionProtocol.xor(ProvisionProtocol.buildServerReply(frame.mac, "192.168.1.10", 30101))
        assertArrayEquals(hex("0000000100000001"), reply.copyOfRange(4, 12))
    }

    @Test fun flyLinkMatchesOriginalSdkAcross156Inputs() {
        val lines = javaClass.getResourceAsStream("/flylink-vectors.tsv")!!.bufferedReader().readLines().filterNot { it.startsWith('#') }
        assertEquals(156, lines.size)
        for (line in lines) {
            val parts = line.split('\t')
            val password = String(Base64.getDecoder().decode(parts[0]), Charsets.UTF_8)
            assertEquals(parts[1].split(',').map(String::toInt), FlyLinkCodec.lengths(password))
        }
    }

    @Test fun flyLinkDatagramsUseLengthCodingAndOriginalFirstByte() {
        for (length in FlyLinkCodec.lengths("password")) {
            val frame = FlyLinkCodec.packet(length)
            assertEquals(length, frame.size)
            assertEquals(0x30.toByte(), frame[0])
            assertTrue(frame.drop(1).all { it == 0.toByte() })
        }
        assertEquals(0xa1, FlyLinkCodec.crc8("123456789".toByteArray()))
    }

    @Test fun bleMatchesKnownWireVectorAndMacOrder() {
        val codec = BleCodec("66:25:A3:A8:54:83")
        assertArrayEquals(hex("DB 06 01 77 44 C1 CB 30 C9"), codec.fragments(1, "abcd").single())
        assertArrayEquals(hex("DB 01 0D D7"), codec.encode(13))
        assertArrayEquals(hex("DB 02 02 77 CA"), codec.fragments(2, "").single())
    }

    @Test fun bleChecksHeaderLengthAndDecryptedChecksum() {
        val codec = BleCodec("66:25:A3:A8:54:83")
        val valid = hex("BD 02 01 66 BE")
        assertArrayEquals(byteArrayOf(0), codec.decode(valid)!!.payload)
        assertEquals(1, codec.decode(valid)!!.opcode)
        for (i in valid.indices) {
            val corrupt = valid.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertNull(codec.decode(corrupt))
        }
        assertNull(codec.decode(hex("BD 00 01 BC")))
    }

    @Test fun bleFragmentationUsesUtf8BytesAndFitsDefaultMtu() {
        val codec = BleCodec("00:00:00:00:00:00")
        val text = "中文网络名称abcdef12345"
        val frames = codec.fragments(1, text)
        val payloads = frames.map { it.copyOfRange(3, it.lastIndex) }
        assertTrue(frames.all { it.size <= 20 })
        payloads.forEachIndexed { i, p -> assertEquals((frames.size shl 4) or (i + 1), p[0].toInt() and 255) }
        assertArrayEquals(text.toByteArray(Charsets.UTF_8), payloads.flatMap { it.drop(1) }.toByteArray())
    }

    @Test fun endpointAndWifiValidationRejectsInvalidInputs() {
        for (value in listOf("256.1.2.3", "127.1", "1.2.3.-1", "01.2.3.4", "1.2.3.4.5")) assertNull(ServerEndpoint.ipv4(value))
        assertArrayEquals(hex("C0 A8 01 0A 75 95"), ServerEndpoint("192.168.1.10", 30101).bytes())
        assertEquals(ServerEndpoint("192.168.1.10", 30101), ServerEndpoint.fromInput(" 192.168.1.10 ", 30101))
        for (value in listOf("example.com", "localhost", "秤.example", "https://example.com", "example.com:80", "::1",
            "x@y", "", "999.1.2.3", "192.168.1.10.", "192.168.1.10:30101", "https://192.168.1.10")) {
            assertThrows(IllegalArgumentException::class.java) { ServerEndpoint.fromInput(value, 30101) }
            assertThrows(IllegalArgumentException::class.java) { ServerEndpoint(value, 30101) }
        }
        assertThrows(IllegalArgumentException::class.java) { ServerEndpoint("1.2.3.4", 0) }
        assertThrows(IllegalArgumentException::class.java) { ServerEndpoint.validateWifi("中".repeat(11), "password", ScaleModel.S9) }
        assertThrows(IllegalArgumentException::class.java) { ServerEndpoint.validateWifi("wifi", "中文密码123", ScaleModel.S7PE) }
    }

    @Test fun serverAddressRejectsUnspecifiedLoopbackMulticastAndBroadcast() {
        for (value in listOf("0.0.0.0", "127.0.0.1", "127.0.1.2", "224.0.0.1", "239.255.255.250", "255.255.255.255"))
            assertThrows(IllegalArgumentException::class.java) { ServerEndpoint.fromInput(value, 30101) }
        for (value in listOf("10.0.0.5", "172.16.0.5", "192.168.1.10", "203.0.113.10"))
            assertEquals(value, ServerEndpoint.fromInput(value, 30101).ip)
    }

    @Test fun bleScanAcceptsS9AndRejectsOtherModels() {
        assertTrue(ScaleModel.S9.matchesBleName("PHICOMM S9"))
        assertTrue(ScaleModel.S9.matchesBleName("PHICOMM S9-A1"))
        assertTrue(ScaleModel.S9.matchesBleName("phicomm s9"))
        for (name in listOf("LAISITECH H10", "H10", "PHICOMM S7", "", "other device"))
            assertFalse(ScaleModel.S9.matchesBleName(name))
        assertFalse(ScaleModel.S7.matchesBleName("PHICOMM S9"))
        assertFalse(ScaleModel.S7PE.matchesBleName("PHICOMM S9"))
    }

    @Test fun removedOrUnknownSavedModelIsIgnoredOnUpgrade() {
        assertEquals(ScaleModel.S9, ScaleModel.fromSavedName("S9"))
        for (name in listOf("H10", "unknown", "", null)) assertNull(ScaleModel.fromSavedName(name))
    }

    @Test fun esptouchMatchesOriginalFrameCountAndTiming() {
        val data = DatumCode("wifi".toByteArray(), hex("112233445566"), "password".toByteArray(), InetAddress.getByName("192.168.1.10"), null)
        assertEquals((5 + 4 + 8 + 4) * 6, data.bytes.size) // 无新版额外 BSSID 帧
        val original = javaClass.getResourceAsStream("/esptouch-original-vector.hex")!!.bufferedReader().readText()
        assertArrayEquals(hex(original), data.bytes)
        val config = EsptouchTaskParameter()
        config.setBroadcast(false)
        assertTrue(config.targetHostname.startsWith("234."))
        assertEquals(55_000, config.waitUdpSendingMillisecond)
        assertEquals(15_000, config.waitUdpReceivingMillisecond)
        assertEquals(18266, config.portListening)
    }
}
