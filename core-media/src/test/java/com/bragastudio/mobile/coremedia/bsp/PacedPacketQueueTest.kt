package com.bragastudio.mobile.coremedia.bsp

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PacedPacketQueueTest {

    private val frameNs = 33_333_333L // 30 fps
    private fun queue(slots: Int = 64, maxLagNs: Long = frameNs * 2) = PacedPacketQueue(slots, 64, maxLagNs)

    private fun pkt(id: Int, size: Int = 20) = ByteArray(size) { id.toByte() }

    /** Enfileira um quadro de [n] pacotes; o primeiro byte de cada pacote é o [firstId] + índice. */
    private fun PacedPacketQueue.frame(n: Int, key: Boolean, now: Long, firstId: Int = 0) {
        beginFrame(key)
        for (i in 0 until n) send(pkt(firstId + i), 20)
        endFrame(now, frameNs)
    }

    private fun PacedPacketQueue.drainAll(): List<Int> {
        val out = ArrayList<Int>()
        val dest = ByteArray(64)
        while (true) {
            val n = pollDue(Long.MAX_VALUE - 1, dest)
            if (n < 0) break
            out += dest[0].toInt()
        }
        return out
    }

    @Test
    fun firstPacketIsImmediateAndTheRestSpreadWithinOneThirdOfTheFrame() {
        val q = queue()
        q.frame(10, key = false, now = 1_000)
        val dest = ByteArray(64)
        val due = ArrayList<Long>()
        // descobre o horário de cada pacote avançando o relógio até ele vencer
        var now = 1_000L
        while (q.pending > 0) {
            val next = q.nextDueNs()
            assertTrue(next >= now)
            now = next
            assertEquals(20, q.pollDue(now, dest))
            due += now
        }
        assertEquals(10, due.size)
        assertEquals("o primeiro sai já", 1_000L, due.first())
        val spread = due.last() - due.first()
        assertEquals("o último sai em 1/3 do intervalo", frameNs / 3, spread)
        assertTrue("saída espaçada, não em rajada", due.zipWithNext().all { (a, b) -> b > a })
        assertTrue("nunca passa de 1/3 do quadro", spread <= frameNs / 3)
    }

    @Test
    fun packetsLeaveInFifoOrderAcrossFrames() {
        val q = queue()
        q.frame(3, key = true, now = 0, firstId = 10)
        q.frame(2, key = false, now = frameNs, firstId = 20)
        assertEquals(listOf(10, 11, 12, 20, 21), q.drainAll())
    }

    @Test
    fun pollDueReturnsNothingBeforeTheScheduledTime() {
        val q = queue()
        q.frame(5, key = false, now = 1_000)
        val dest = ByteArray(64)
        assertEquals(20, q.pollDue(1_000, dest)) // o primeiro
        assertEquals("o segundo ainda não venceu", -1, q.pollDue(1_000, dest))
        assertTrue(q.nextDueNs() > 1_000)
    }

    @Test
    fun singlePacketFrameIsImmediate() {
        val q = queue()
        q.frame(1, key = false, now = 5_000)
        assertEquals(5_000L, q.nextDueNs())
    }

    @Test
    fun emptyQueueHasNoDueTime() {
        val q = queue()
        assertEquals(Long.MAX_VALUE, q.nextDueNs())
        assertEquals(-1, q.pollDue(Long.MAX_VALUE - 1, ByteArray(64)))
    }

    @Test
    fun packetsLargerThanASlotAreDroppedAndFlagOverflow() {
        val q = queue()
        q.beginFrame(false)
        q.send(ByteArray(65), 65)
        q.endFrame(0, frameNs)
        assertEquals(0, q.pending)
        assertEquals(1L, q.droppedPackets)
        assertTrue(q.consumeOverflow())
        assertFalse("o aviso é consumido", q.consumeOverflow())
    }

    @Test
    fun fullQueueDropsNonKeyFramesButKeepsTheKeyFrame() {
        val q = queue(slots = 8)
        q.frame(3, key = true, now = 0, firstId = 1) // IDR em espera
        q.frame(3, key = false, now = 0, firstId = 10) // P em espera
        // novo quadro P não cabe inteiro (só 2 slots livres): overflow
        q.frame(4, key = false, now = 0, firstId = 20)
        assertTrue(q.consumeOverflow())
        assertEquals("só o IDR sobrevive", listOf(1, 2, 3), q.drainAll())
        assertTrue(q.droppedPackets >= 4)
    }

    @Test
    fun stalledSenderTriggersDropOfNonKeyFramesAndIdrRequest() {
        val q = queue(slots = 256, maxLagNs = frameNs * 2)
        q.frame(2, key = true, now = 0, firstId = 1)
        // o consumidor travou: 3 quadros depois o mais antigo está atrasado mais de 2 quadros
        q.frame(2, key = false, now = frameNs, firstId = 10)
        q.frame(2, key = false, now = frameNs * 2, firstId = 20)
        assertFalse("ainda dentro do limite", q.consumeOverflow())
        q.frame(2, key = false, now = frameNs * 3, firstId = 30)
        assertTrue("passou de 2 quadros de atraso", q.consumeOverflow())
        assertEquals("só o IDR ficou na fila", listOf(1, 2), q.drainAll())
    }

    @Test
    fun queueNeverGrowsBeyondItsSlots() {
        val q = queue(slots = 16)
        repeat(100) { q.frame(5, key = false, now = it * frameNs) }
        assertTrue(q.pending <= 16)
    }

    @Test
    fun clearEmptiesTheQueueAndSlotsAreReusable() {
        val q = queue(slots = 8)
        q.frame(8, key = false, now = 0)
        assertEquals(8, q.pending)
        q.clear()
        assertEquals(0, q.pending)
        q.frame(8, key = false, now = 0)
        assertEquals(8, q.pending)
    }

    @Test
    fun slotsAreRecycledWithoutCorruption() {
        val q = queue(slots = 4)
        var id = 0
        repeat(50) {
            q.frame(3, key = false, now = it * frameNs, firstId = id)
            assertEquals(listOf(id, id + 1, id + 2).map { v -> v and 0x7F }, q.drainAll().map { v -> v and 0x7F })
            id += 3
        }
    }

    /**
     * E-1: a thread de envio tira pacotes de quadros anteriores ENQUANTO o produtor empacota o quadro
     * atual. Antes da correção, o endFrame calculava a posição dos pacotes do quadro relativa à cabeça
     * da fila no beginFrame; depois do poll, os horários iam para as posições erradas e o primeiro
     * pacote do quadro ficava com horário infinito, travando a fila.
     */
    @Test
    fun pollDuringPacketizationDoesNotLeaveThePacketsOfTheFrameUnscheduled() {
        val q = queue()
        q.frame(1, key = false, now = 0, firstId = 1)
        val dest = ByteArray(64)

        q.beginFrame(false)
        q.send(pkt(2), 20)
        assertEquals("a thread de envio tira o pacote do quadro anterior", 20, q.pollDue(0, dest))
        q.send(pkt(3), 20)
        q.endFrame(frameNs, frameNs)

        assertEquals("o primeiro pacote do quadro novo sai na hora", frameNs, q.nextDueNs())
        assertEquals(listOf(2, 3), q.drainAll())
        assertEquals(0, q.pending)
    }

    @Test
    fun pollDuringPacketizationOfAKeyFrameDoesNotStallTheQueueForever() {
        val q = queue(slots = 8, maxLagNs = Long.MAX_VALUE / 4)
        q.frame(2, key = false, now = 0, firstId = 1)
        val dest = ByteArray(64)

        q.beginFrame(true)
        q.send(pkt(10), 20)
        assertEquals(20, q.pollDue(frameNs, dest))
        assertEquals(20, q.pollDue(frameNs, dest))
        q.send(pkt(11), 20)
        q.endFrame(frameNs, frameNs)

        // Antes da correção o IDR ficava na cabeça com horário infinito e nunca era descartado.
        repeat(5) { q.frame(1, key = false, now = frameNs * (2 + it), firstId = 20 + it) }
        assertEquals(listOf(10, 11, 20, 21, 22, 23, 24), q.drainAll())
    }

    /**
     * Teste concorrente: 1 produtor (encoder) e 1 consumidor (bsp-sender) reais, como no pipeline. O
     * consumidor tira os pacotes assim que vencem; com slots de sobra e sem limite de atraso, nenhum
     * pacote pode ser descartado e todos têm de sair em ordem.
     */
    @Test
    fun concurrentProducerAndConsumerDeliverEveryPacketInOrder() {
        val frames = 4_000
        val packetsPerFrame = intArrayOf(1, 3, 7, 2, 12, 5)
        val total = (0 until frames).sumOf { packetsPerFrame[it % packetsPerFrame.size] }
        // slots para todos os pacotes: o teste não pode depender de a thread de envio acompanhar (CI lento)
        val q = PacedPacketQueue(slotCount = total, slotSize = 64, maxLagNs = Long.MAX_VALUE / 4)
        val received = IntArray(total)
        var receivedCount = 0
        val producerDone = AtomicBoolean(false)
        val errors = ConcurrentLinkedQueue<Throwable>()

        val consumer = Thread {
            try {
                val dest = ByteArray(64)
                val deadline = System.nanoTime() + 20_000_000_000L
                while (System.nanoTime() < deadline) {
                    val n = q.pollDue(Long.MAX_VALUE - 1, dest)
                    if (n > 0) {
                        received[receivedCount++] = ByteBuffer.wrap(dest, 0, 4).int
                    } else if (producerDone.get() && q.pending == 0) {
                        break
                    } else if (producerDone.get()) {
                        // produtor terminou e ainda há pacote sem horário: é a fila travada (E-1)
                        Thread.sleep(1)
                        if (q.nextDueNs() == Long.MAX_VALUE && q.pending > 0) break
                    }
                }
            } catch (t: Throwable) {
                errors += t
            }
        }
        consumer.start()

        var seq = 0
        val packet = ByteArray(64)
        for (f in 0 until frames) {
            q.beginFrame(key = f % 30 == 0)
            repeat(packetsPerFrame[f % packetsPerFrame.size]) {
                ByteBuffer.wrap(packet, 0, 4).putInt(seq++)
                q.send(packet, 20)
                Thread.yield() // dá chance à thread de envio de tirar pacotes no meio do quadro
            }
            q.endFrame(0L, 0L)
        }
        producerDone.set(true)
        consumer.join(30_000)

        assertTrue("erros na thread de envio: $errors", errors.isEmpty())
        assertFalse("a thread de envio terminou", consumer.isAlive)
        assertEquals("nenhum pacote descartado", 0L, q.droppedPackets)
        assertEquals("fila esvaziada (sem pacote preso com horário infinito)", 0, q.pending)
        assertEquals("todos os pacotes entregues", total, receivedCount)
        for (i in 0 until total) assertEquals("ordem FIFO no pacote $i", i, received[i])
    }

    /** Exceção no meio do empacotamento: o quadro pela metade não pode ficar travando a fila. */
    @Test
    fun unfinishedFrameIsDroppedInsteadOfStallingTheQueue() {
        val q = queue(slots = 8, maxLagNs = Long.MAX_VALUE / 4)
        q.beginFrame(true)
        q.send(pkt(1), 20)
        q.send(pkt(2), 20) // o endFrame nunca vem (o encoder engoliu a exceção)
        // o quadro pela metade sai; o P seguinte também (sem o anterior ele não decodifica até o IDR)
        q.frame(2, key = false, now = frameNs, firstId = 10)
        assertTrue("pede IDR", q.consumeOverflow())
        assertEquals(4L, q.droppedPackets)
        assertEquals(emptyList<Int>(), q.drainAll())
        // a fila não travou: o IDR pedido sai normalmente e os slots voltaram todos
        q.frame(2, key = true, now = frameNs * 2, firstId = 20)
        assertEquals(listOf(20, 21), q.drainAll())
        q.frame(8, key = false, now = frameNs * 3, firstId = 30)
        assertFalse(q.consumeOverflow())
        assertEquals(8, q.pending)
    }

    @Test
    fun audioStylePacketsAreImmediateAndNeverDroppedAsNonKey() {
        val q = PacedPacketQueue(8, 64, Long.MAX_VALUE / 4)
        repeat(5) {
            q.beginFrame(true)
            q.send(pkt(it), 20)
            q.endFrame(0, 0)
        }
        assertFalse(q.consumeOverflow())
        assertEquals(listOf(0, 1, 2, 3, 4), q.drainAll())
    }
}
