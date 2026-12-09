package com.bragastudio.mobile.camera.usb.ptp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PtpSessionTest {

    @Test
    fun commandContainerLayout() {
        val bytes = PtpContainer.encodeCommand(PtpOperation.GET_OBJECT, 7, listOf(0xFFFFC002.toInt()))
        assertEquals(16, bytes.size)
        val header = PtpContainer.parseHeader(bytes)
        assertEquals(16L, header.length)
        assertEquals(PtpContainerType.COMMAND, header.type)
        assertEquals(PtpOperation.GET_OBJECT, header.code)
        assertEquals(7, header.transactionId)
        // little-endian: 02 C0 FF FF
        assertArrayEquals(byteArrayOf(0x02, 0xC0.toByte(), 0xFF.toByte(), 0xFF.toByte()), bytes.copyOfRange(12, 16))
        assertEquals(listOf(0xFFFFC002.toInt()), PtpContainer.parse(bytes).params())
    }

    @Test
    fun responseAndEventContainersParse() {
        val response = PtpContainer.encode(PtpContainerType.RESPONSE, PtpResponseCode.OK, 3, PtpWriter().u32(5).u32(6).toByteArray())
        val parsed = PtpContainer.parse(response)
        assertEquals(PtpContainerType.RESPONSE, parsed.type)
        assertEquals(listOf(5, 6), parsed.params())
        val event = PtpContainer.parse(PtpContainer.encode(PtpContainerType.EVENT, 0xC203, 0, PtpWriter().u32(0xD21E).toByteArray()))
        assertEquals(0xC203, event.code)
        assertEquals(listOf(0xD21E), event.params())
    }

    @Test
    fun openSessionUsesTransactionZeroThenCounts() {
        val device = FakePtpDevice()
        val session = PtpSession(device)
        session.openSession()
        session.transaction(0x9201, listOf(1, 0, 0))
        session.transaction(0x9201, listOf(2, 0, 0))
        assertEquals(listOf(0, 1, 2), device.commands.map { it.transactionId })
        assertEquals(listOf(1), device.commands.first().params)
        assertEquals(1, session.sessionId)
    }

    @Test
    fun alreadyOpenSessionIsAccepted() {
        val device = FakePtpDevice(handler = { FakePtpDevice.Reply(PtpResponseCode.SESSION_ALREADY_OPEN) })
        PtpSession(device).openSession()
    }

    @Test
    fun dataInPhaseIsReturnedWithTheResponse() {
        val info = deviceInfoBytes()
        val device = FakePtpDevice(handler = { FakePtpDevice.Reply(data = info) })
        val parsed = PtpSession(device).getDeviceInfo()
        assertEquals("Sony Corporation", parsed.manufacturer)
        assertEquals("ZV-E10", parsed.model)
        assertEquals("1.00", parsed.deviceVersion)
        assertEquals("ABC123", parsed.serialNumber)
        assertTrue(parsed.supports(0x9201))
        assertEquals(listOf(0xC201, 0xC203), parsed.events)
    }

    @Test
    fun bytesLeftOverFromOneReadStartTheNextContainer() {
        val payload = ByteArray(1000) { it.toByte() }
        val device = FakePtpDevice(coalesce = true, handler = { FakePtpDevice.Reply(data = payload, params = listOf(42)) })
        val session = PtpSession(device)
        val response = session.getObject(1)
        assertTrue(response.isOk)
        assertArrayEquals(payload, response.data)
        assertEquals(listOf(42), response.params)
        // a sessão segue sincronizada
        assertTrue(session.transaction(0x1001).isOk)
    }

    @Test
    fun largeDataPhaseArrivesInChunks() {
        val payload = ByteArray(300_000) { (it * 7).toByte() }
        val device = FakePtpDevice(handler = { FakePtpDevice.Reply(data = payload) })
        assertArrayEquals(payload, PtpSession(device).getObject(1).data)
    }

    @Test
    fun zeroLengthPacketsAreSkipped() {
        val device = FakePtpDevice(zeroLengthBeforeResponse = true, handler = { FakePtpDevice.Reply(data = byteArrayOf(1, 2, 3)) })
        val response = PtpSession(device).getObject(1)
        assertArrayEquals(byteArrayOf(1, 2, 3), response.data)
    }

    @Test
    fun dataOutPhaseIsSentAndEndsWithZeroLengthPacketOnFullPacket() {
        val device = FakePtpDevice(maxPacketSize = 64)
        val session = PtpSession(device)
        // 12 de cabeçalho + 52 de dados = 64 (um pacote cheio): precisa do pacote vazio no fim
        val value = ByteArray(52) { 9 }
        assertTrue(session.setDevicePropValue(0x5007, value).isOk)
        val command = device.commands.single()
        assertEquals(PtpOperation.SET_DEVICE_PROP_VALUE, command.code)
        assertEquals(listOf(0x5007), command.params)
        assertArrayEquals(value, command.data)
        assertEquals(1, device.zeroLengthWrites)
    }

    @Test
    fun staleContainersFromAnOlderTransactionAreDiscarded() {
        val device = FakePtpDevice()
        device.enqueueRaw(PtpContainer.encode(PtpContainerType.RESPONSE, PtpResponseCode.OK, 99))
        val session = PtpSession(device)
        assertTrue(session.transaction(0x1001).isOk)
        assertFalse(session.isBroken)
    }

    @Test
    fun refusedOperationKeepsTheSessionUsable() {
        var refuse = true
        val device = FakePtpDevice(handler = { FakePtpDevice.Reply(if (refuse) PtpResponseCode.DEVICE_BUSY else PtpResponseCode.OK) })
        val session = PtpSession(device)
        val busy = session.getObject(0xFFFFC002.toInt())
        assertEquals(PtpResponseCode.DEVICE_BUSY, busy.code)
        assertTrue(PtpResponseCode.isTransient(busy.code))
        assertFalse(session.isBroken)
        refuse = false
        assertTrue(session.transaction(0x1001).isOk)
        try {
            busy.requireOk()
            fail("deveria lançar")
        } catch (e: PtpResponseException) {
            assertEquals(PtpResponseCode.DEVICE_BUSY, e.code)
        }
    }

    @Test
    fun transportFailureBreaksTheSession() {
        val device = FakePtpDevice()
        val session = PtpSession(device)
        device.failReads = true
        try {
            session.transaction(0x1001)
            fail("deveria lançar")
        } catch (e: PtpIoException) {
            assertTrue(session.isBroken)
        }
        try {
            session.transaction(0x1001)
            fail("deveria lançar")
        } catch (e: PtpIoException) {
            assertTrue(e.message!!.contains("interrompida"))
        }
    }

    @Test
    fun eventsComeFromTheInterruptEndpoint() {
        val device = FakePtpDevice(hasInterruptEndpoint = true)
        device.events.addLast(PtpContainer.encode(PtpContainerType.EVENT, 0xC203, 0, PtpWriter().u32(0x5007).toByteArray()))
        val session = PtpSession(device)
        assertTrue(session.supportsEvents)
        assertEquals(PtpEvent(0xC203, listOf(0x5007)), session.readEvent(10))
        assertNull(session.readEvent(10))
    }

    @Test
    fun closeSendsCloseSessionAndClosesThePipe() {
        val device = FakePtpDevice()
        val session = PtpSession(device)
        session.openSession()
        session.close()
        assertEquals(PtpOperation.CLOSE_SESSION, device.commands.last().code)
        assertTrue(device.closed)
        assertEquals(0, session.sessionId)
    }

    @Test
    fun storageIdsAndInfoParse() {
        val device = FakePtpDevice(
            handler = { command ->
                when (command.code) {
                    PtpOperation.GET_STORAGE_IDS -> FakePtpDevice.Reply(data = PtpWriter().u32(1).u32(0x00010001).toByteArray())

                    PtpOperation.GET_STORAGE_INFO -> FakePtpDevice.Reply(
                        data = PtpWriter().u16(4).u16(3).u16(0).u64(64_000_000_000).u64(10_000_000_000).u32(1234)
                            .string("Cartão SD").string("SONY").toByteArray(),
                    )

                    else -> FakePtpDevice.Reply()
                }
            },
        )
        val session = PtpSession(device)
        assertEquals(listOf(0x00010001L), session.getStorageIds())
        val info = session.getStorageInfo(0x00010001)
        assertEquals(64_000_000_000, info.maxCapacityBytes)
        assertEquals(10_000_000_000, info.freeSpaceBytes)
        assertEquals("SONY", info.volumeLabel)
        assertEquals(listOf(0x00010001), device.commands.last().params)
    }

    @Test
    fun valuesRoundTripByType() {
        val bytes = PtpValues.encode(PtpDataType.INT16, -700)
        assertEquals(PtpValue.Number(-700), PtpValues.read(PtpReader(bytes), PtpDataType.INT16))
        val u32 = PtpValues.encode(PtpDataType.UINT32, 0xFFFFFFFFL)
        assertEquals(PtpValue.Number(0xFFFFFFFFL), PtpValues.read(PtpReader(u32), PtpDataType.UINT32))
        val text = PtpValues.encodeText("ZV-E10")
        assertEquals(PtpValue.Text("ZV-E10"), PtpValues.read(PtpReader(text), PtpDataType.STRING))
        val array = PtpWriter().u32(2).u16(100).u16(200).toByteArray()
        assertEquals(PtpValue.Array(listOf(100L, 200L)), PtpValues.read(PtpReader(array), PtpDataType.UINT16 or PtpDataType.ARRAY_FLAG))
    }

    @Test(expected = PtpProtocolException::class)
    fun shortDataIsAProtocolError() {
        PtpReader(byteArrayOf(1, 0)).u32()
    }

    @Test(expected = PtpProtocolException::class)
    fun arrayLongerThanTheDataIsRejected() {
        PtpReader(PtpWriter().u32(1_000_000).u16(1).toByteArray()).u16Array()
    }

    private fun deviceInfoBytes(): ByteArray = PtpWriter()
        .u16(100)
        .u32(0x11)
        .u16(100)
        .string("Sony PTP Extensions")
        .u16(0)
        .u32(3).u16(0x1001).u16(0x1002).u16(0x9201)
        .u32(2).u16(0xC201).u16(0xC203)
        .u32(1).u16(0x5007)
        .u32(0)
        .u32(1).u16(0x3801)
        .string("Sony Corporation")
        .string("ZV-E10")
        .string("1.00")
        .string("ABC123")
        .toByteArray()
}
