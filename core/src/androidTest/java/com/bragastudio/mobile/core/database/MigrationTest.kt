package com.bragastudio.mobile.core.database

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Valida as migrações do Room 1 → 2 → 3 → 4 → 5 contra os schemas exportados em
 * core/schemas/.../BdsmDatabase/ (1.json a 5.json; 4.json e 5.json são gerados pelo build do
 * Room e devem ser commitados).
 *
 * Os JSONs 1.json e 2.json foram derivados do 3.json + SQL das migrações, já que
 * o Room só exporta o schema corrente; eles são fixtures de teste e não devem ser
 * editados à mão fora do contexto de uma migração.
 *
 * Requer device/emulador para executar: `./gradlew :core:connectedDebugAndroidTest`
 * (os testes usam androidTest assets que apontam para core/schemas).
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        BdsmDatabase::class.java,
    )

    // ---- 2 -> 3 -------------------------------------------------------------

    @Test
    fun migracao2Para3_adicionaContentUri_preservandoDados() {
        helper.createDatabase("migracao-2-3", 2).apply {
            insertRecordingV2(this, "rec-002")
            close()
        }

        val db = helper.runMigrationsAndValidate(
            "migracao-2-3",
            3,
            true,
            BdsmDatabase.MIGRATION_2_3,
        )
        try {
            assertRecordingPresent(db, "rec-002")
            assertColumnExists(db, "recording_table", "contentUri")
        } finally {
            db.close()
        }
    }

    // ---- 3 -> 4 -------------------------------------------------------------

    @Test
    fun migracao3Para4_deduplicaLutsPorFilePath_mantendoAAtiva() {
        helper.createDatabase("migracao-3-4", 3).apply {
            // Duas linhas para o mesmo arquivo: a ativa deve sobreviver (mesmo sendo a mais antiga).
            insertLut(this, id = "lut-a", filePath = "/luts/a.cube", isActive = 1, modificationDate = 100L)
            insertLut(this, id = "lut-b", filePath = "/luts/a.cube", isActive = 0, modificationDate = 900L)
            // Sem ativa: sobrevive a mais recente.
            insertLut(this, id = "lut-c", filePath = "/luts/c.cube", isActive = 0, modificationDate = 100L)
            insertLut(this, id = "lut-d", filePath = "/luts/c.cube", isActive = 0, modificationDate = 500L)
            // Linha única não é tocada.
            insertLut(this, id = "lut-e", filePath = "/luts/e.cube", isActive = 0, modificationDate = 1L)
            insertRecordingV2(this, "rec-004")
            close()
        }

        val db = helper.runMigrationsAndValidate(
            "migracao-3-4",
            4,
            true,
            BdsmDatabase.MIGRATION_3_4,
        )
        try {
            val ids = mutableListOf<String>()
            db.query("SELECT id FROM lut_table ORDER BY id").use { c ->
                while (c.moveToNext()) ids += c.getString(0)
            }
            assertEquals(listOf("lut-a", "lut-d", "lut-e"), ids)
            assertRecordingPresent(db, "rec-004")
            assertIndexExists(db, "index_lut_table_filePath")
            assertIndexExists(db, "index_recording_table_filePath")
        } finally {
            db.close()
        }
    }

    @Test
    fun migracao3Para4_preservaFavoritoDaGravacao() {
        helper.createDatabase("migracao-3-4-fav", 3).apply {
            insertRecordingV2(this, "rec-fav")
            execSQL("UPDATE recording_table SET isFavorite = 1 WHERE id = 'rec-fav'")
            close()
        }
        val db = helper.runMigrationsAndValidate("migracao-3-4-fav", 4, true, BdsmDatabase.MIGRATION_3_4)
        try {
            db.query("SELECT isFavorite FROM recording_table WHERE id = 'rec-fav'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun migracao1Para4_rodaCadeiaCompleta() {
        helper.createDatabase("migracao-1-4", 1).close()
        val db = helper.runMigrationsAndValidate("migracao-1-4", 4, true, *BdsmDatabase.ALL_MIGRATIONS)
        db.close()
    }

    // ---- 4 -> 5 -------------------------------------------------------------

    @Test
    fun migracao4Para5_adicionaColunasDeLut_preservandoGravacoesELuts() {
        helper.createDatabase("migracao-4-5", 4).apply {
            insertRecordingV2(this, "rec-005")
            execSQL("UPDATE recording_table SET isFavorite = 1, contentUri = 'content://pasta/rec-005' WHERE id = 'rec-005'")
            insertLut(this, id = "lut-x", filePath = "/luts/x.cube", isActive = 1, modificationDate = 5L)
            close()
        }

        val db = helper.runMigrationsAndValidate("migracao-4-5", 5, true, BdsmDatabase.MIGRATION_4_5)
        try {
            // Gravação antiga: dados intactos e as quatro colunas novas nascem NULL ("sem LUT marcada").
            db.query(
                "SELECT isFavorite, contentUri, lutRelativePath, lutSha256, lutName, lutIntensity " +
                    "FROM recording_table WHERE id = 'rec-005'",
            ).use { c ->
                assertTrue("recording rec-005 deve existir após a migração", c.moveToFirst())
                assertEquals(1, c.getInt(0))
                assertEquals("content://pasta/rec-005", c.getString(1))
                for (i in 2..5) assertTrue("coluna nova ${c.getColumnName(i)} deve nascer NULL", c.isNull(i))
            }

            // As colunas aceitam o registro de uma LUT (REAL na intensidade).
            db.execSQL(
                "UPDATE recording_table SET lutRelativePath = ?, lutSha256 = ?, lutName = ?, lutIntensity = ? WHERE id = 'rec-005'",
                arrayOf<Any?>("cinema/look.cube", "ab".repeat(32), "cinema / look", 0.75),
            )
            db.query("SELECT lutRelativePath, lutSha256, lutName, lutIntensity FROM recording_table WHERE id = 'rec-005'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("cinema/look.cube", c.getString(0))
                assertEquals("ab".repeat(32), c.getString(1))
                assertEquals("cinema / look", c.getString(2))
                assertEquals(0.75f, c.getFloat(3), 0.0001f)
            }

            // lut_table não é tocada pela migração.
            db.query("SELECT isActive FROM lut_table WHERE id = 'lut-x'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
            assertIndexExists(db, "index_lut_table_filePath")
            assertIndexExists(db, "index_recording_table_filePath")
        } finally {
            db.close()
        }
    }

    @Test
    fun migracao1Para5_rodaCadeiaCompleta() {
        helper.createDatabase("migracao-1-5", 1).close()
        val db = helper.runMigrationsAndValidate("migracao-1-5", 5, true, *BdsmDatabase.ALL_MIGRATIONS)
        try {
            assertColumnExists(db, "recording_table", "lutRelativePath")
            assertColumnExists(db, "recording_table", "lutIntensity")
        } finally {
            db.close()
        }
    }

    // ---- 1 -> 2 -> 3 --------------------------------------------------------

    @Test
    fun migracao1Para3_rodaCadeiaInteira_preservandoLuts() {
        helper.createDatabase("migracao-1-3", 1).apply {
            execSQL(
                """
                INSERT INTO lut_table (
                    id, fileName, displayName, description, filePath, type, sizeBytes,
                    creationDate, modificationDate, isActive, isBuiltIn, category,
                    author, version, checksumSha256
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf<Any?>(
                    "lut-001", "velvia.json", "Velvia", null,
                    "/storage/emulated/0/BSM/LUTs/velvia.json", "CUBE", 4096L,
                    1_723_000_000_000L, 1_723_000_000_000L, 1L, 0L,
                    null, null, null, null,
                ),
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(
            "migracao-1-3",
            3,
            true,
            BdsmDatabase.MIGRATION_1_2,
            BdsmDatabase.MIGRATION_2_3,
        )
        try {
            db.query("SELECT id FROM lut_table WHERE id = ?", arrayOf("lut-001")).use { c ->
                assertTrue("registro lut-001 deve sobreviver à migração", c.moveToFirst())
            }
            assertColumnExists(db, "recording_table", "contentUri")
        } finally {
            db.close()
        }
    }

    // ---- helpers ------------------------------------------------------------

    private fun insertRecordingV2(db: SupportSQLiteDatabase, id: String) {
        db.execSQL(
            """
            INSERT INTO recording_table (
                id, fileName, filePath, thumbnailPath, durationMs, sizeBytes,
                resolution, frameRate, codec, bitrate, audioCodec, audioSampleRate,
                createdAt, isFavorite, status, projectTag
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf<Any?>(
                id,
                "grabacao_$id.mp4",
                "/storage/emulated/0/Movies/BSM/grabacao_$id.mp4",
                "/storage/emulated/0/Movies/BSM/grabacao_$id.jpg",
                62_400L,
                8_200_000L,
                "1920x1080",
                30,
                "h264",
                12_000_000,
                "aac",
                48_000,
                1_723_123_456_789L,
                0L,
                "COMPLETED",
                null,
            ),
        )
    }

    private fun assertRecordingPresent(db: SupportSQLiteDatabase, id: String) {
        db.query(
            "SELECT id, fileName, contentUri FROM recording_table WHERE id = ?",
            arrayOf(id),
        ).use { c ->
            assertTrue("recording $id deve existir após a migração", c.moveToFirst())
            val contentUriIdx = c.getColumnIndexOrThrow("contentUri")
            assertTrue("contentUri deve ser NULL no registro migrado", c.isNull(contentUriIdx))
        }
    }

    private fun insertLut(
        db: SupportSQLiteDatabase,
        id: String,
        filePath: String,
        isActive: Int,
        modificationDate: Long,
    ) {
        db.execSQL(
            """
            INSERT INTO lut_table (
                id, fileName, displayName, description, filePath, type, sizeBytes,
                creationDate, modificationDate, isActive, isBuiltIn, category,
                author, version, checksumSha256
            ) VALUES (?, ?, ?, NULL, ?, '3D LUT', 10, 1, ?, ?, 0, NULL, NULL, NULL, NULL)
            """.trimIndent(),
            arrayOf<Any?>(id, "$id.cube", id, filePath, modificationDate, isActive.toLong()),
        )
    }

    private fun assertIndexExists(db: SupportSQLiteDatabase, name: String) {
        db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND name = ?", arrayOf(name)).use { c ->
            assertTrue("índice $name deve existir", c.moveToFirst())
        }
    }

    private fun assertColumnExists(db: SupportSQLiteDatabase, table: String, column: String) {
        db.query("PRAGMA table_info($table)").use { c ->
            var found = false
            while (c.moveToNext()) {
                if (c.getString(1) == column) {
                    found = true
                    break
                }
            }
            assertTrue("coluna $column deve existir em $table", found)
        }
    }
}
