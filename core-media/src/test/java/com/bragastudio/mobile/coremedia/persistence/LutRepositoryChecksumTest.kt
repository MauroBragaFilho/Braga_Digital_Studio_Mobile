package com.bragastudio.mobile.coremedia.persistence

import android.content.Context
import com.bragastudio.mobile.core.database.LutDao
import com.bragastudio.mobile.core.database.LutEntity
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * `syncLutsFromDisk` mantém `lut_table.checksumSha256` (Fase 1, item 1). Sem Hilt aqui: o
 * repositório calcula o hash sozinho (o cache do Link é opcional).
 */
class LutRepositoryChecksumTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var ext: File
    private lateinit var luts: File
    private lateinit var dao: FakeLutDao
    private lateinit var context: Context

    @Before
    fun setUp() {
        ext = tmp.newFolder("ext")
        luts = File(ext, "luts").apply { mkdirs() }
        dao = FakeLutDao()
        context = mockk()
        every { context.getExternalFilesDir(null) } returns ext
    }

    private fun cube(n: Int = 2): ByteArray = buildString {
        append("LUT_3D_SIZE $n\n")
        val d = (n - 1).toFloat()
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) append("${r / d} ${g / d} ${b / d}\n")
    }.toByteArray()

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun row(file: File, checksum: String?, size: Long, modified: Long, active: Boolean = false, name: String = "Nome") = LutEntity(
        id = "id-" + file.name,
        fileName = file.name,
        displayName = name,
        filePath = file.absolutePath,
        type = "3D LUT",
        sizeBytes = size,
        creationDate = 1L,
        modificationDate = modified,
        isActive = active,
        isBuiltIn = false,
        checksumSha256 = checksum,
    )

    /** O construtor já dispara uma sincronização; a chamada explícita espera o resultado. */
    private fun sync() = runBlocking { LutRepositoryImpl(dao, context).syncLutsFromDisk() }

    @Test
    fun lutNova_recebeChecksumTamanhoEDataDoArquivo() {
        val bytes = cube()
        val file = File(luts, "cinema/look.cube").apply {
            parentFile!!.mkdirs()
            writeBytes(bytes)
        }

        sync()

        val r = dao.byPath(file.absolutePath)!!
        assertEquals(sha256(bytes), r.checksumSha256)
        assertEquals(file.length(), r.sizeBytes)
        assertEquals(file.lastModified(), r.modificationDate)
    }

    @Test
    fun linhaAntigaSemChecksum_ePreenchidaSemMexerEmAtivoENome() {
        val bytes = cube()
        val file = File(luts, "look.cube").apply { writeBytes(bytes) }
        dao.put(row(file, checksum = null, size = 1L, modified = 123L, active = true, name = "Meu look"))

        sync()

        val r = dao.byPath(file.absolutePath)!!
        assertEquals(sha256(bytes), r.checksumSha256)
        assertEquals(file.length(), r.sizeBytes)
        assertEquals(file.lastModified(), r.modificationDate)
        assertTrue(r.isActive)
        assertEquals("Meu look", r.displayName)
    }

    @Test
    fun checksumValido_naoERecalculado() {
        val file = File(luts, "look.cube").apply { writeBytes(cube()) }
        val known = "b".repeat(64)
        dao.put(row(file, checksum = known, size = file.length(), modified = file.lastModified()))

        sync()

        assertEquals(known, dao.byPath(file.absolutePath)!!.checksumSha256)
        assertEquals(0, dao.checksumUpdates)
    }

    @Test
    fun arquivoTrocado_recalculaOChecksum() {
        val novo = cube(3)
        val file = File(luts, "look.cube").apply { writeBytes(novo) }
        dao.put(row(file, checksum = "c".repeat(64), size = 999L, modified = file.lastModified() - 5_000))

        sync()

        val r = dao.byPath(file.absolutePath)!!
        assertEquals(sha256(novo), r.checksumSha256)
        assertEquals(file.length(), r.sizeBytes)
    }

    @Test
    fun lut1d_naoEntraNemRecebeChecksum() {
        val file = File(luts, "um-d.cube").apply { writeText("LUT_1D_SIZE 2\n0 0 0\n1 1 1\n") }

        sync()

        assertNull(dao.byPath(file.absolutePath))
        assertEquals(0, dao.checksumUpdates)
    }

    @Test
    fun sha256Hex_igualAoDoLink() {
        val bytes = cube()
        val file = File(luts, "x.cube").apply { writeBytes(bytes) }
        assertEquals(sha256(bytes), LutRepositoryImpl.sha256Hex(file))
        assertEquals("", LutRepositoryImpl.sha256Hex(File(luts, "nao-existe.cube")))
    }

    /** LutDao em memória (o suficiente para a sincronização). */
    private class FakeLutDao : LutDao {
        private val rows = MutableStateFlow<Map<String, LutEntity>>(emptyMap())

        @Volatile var checksumUpdates = 0
            private set

        fun put(e: LutEntity) = synchronized(this) { rows.value = rows.value + (e.id to e) }

        fun byPath(path: String): LutEntity? = rows.value.values.firstOrNull { it.filePath == path }

        override suspend fun insertLut(lut: LutEntity) = put(lut)

        override suspend fun updateLut(lut: LutEntity) = put(lut)

        override suspend fun deleteLutById(id: String) = synchronized(this) { rows.value = rows.value - id }

        override suspend fun getLutById(id: String): LutEntity? = rows.value[id]

        override fun getAllLuts(): Flow<List<LutEntity>> = rows.map { it.values.toList() }

        override suspend fun getAllLutsSync(): List<LutEntity> = rows.value.values.toList()

        override fun getBuiltInLuts(): Flow<List<LutEntity>> = rows.map { m -> m.values.filter { it.isBuiltIn } }

        override fun getUserImportedLuts(): Flow<List<LutEntity>> = rows.map { m -> m.values.filter { !it.isBuiltIn } }

        override fun getActiveLut(): Flow<LutEntity?> = rows.map { m -> m.values.firstOrNull { it.isActive } }

        override suspend fun clearActiveLut() = deactivateAll()

        override suspend fun setActiveLut(id: String) = synchronized(this) {
            rows.value = rows.value.mapValues { (k, v) -> if (k == id) v.copy(isActive = true) else v }
        }

        override suspend fun getLutByFilePath(filePath: String): LutEntity? = byPath(filePath)

        override suspend fun insertIfAbsent(lut: LutEntity): Long {
            synchronized(this) {
                if (rows.value.values.any { it.filePath == lut.filePath } || rows.value.containsKey(lut.id)) return -1L
                rows.value = rows.value + (lut.id to lut)
                return 1L
            }
        }

        override suspend fun activateOnly(id: String) = synchronized(this) {
            rows.value = rows.value.mapValues { (k, v) -> v.copy(isActive = k == id) }
        }

        override suspend fun deactivateAll() = synchronized(this) {
            rows.value = rows.value.mapValues { (_, v) -> v.copy(isActive = false) }
        }

        override suspend fun updateFileChecksum(id: String, checksumSha256: String, sizeBytes: Long, modificationDate: Long) {
            synchronized(this) {
                checksumUpdates++
                val r = rows.value[id] ?: return
                rows.value = rows.value + (id to r.copy(checksumSha256 = checksumSha256, sizeBytes = sizeBytes, modificationDate = modificationDate))
            }
        }
    }
}
