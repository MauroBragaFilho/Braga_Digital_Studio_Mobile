package com.bragastudio.mobile.network

import android.content.Context
import com.bragastudio.mobile.core.database.RecordingEntity
import com.bragastudio.mobile.core.repository.RecordingRepository
import com.bragastudio.mobile.network.auth.FakeAuthStore
import com.bragastudio.mobile.network.auth.LinkAuthManager
import com.bragastudio.mobile.network.service.TransferNotifier
import com.bragastudio.mobile.network.sharing.DeviceInfoResponse
import com.bragastudio.mobile.network.sharing.DeviceInfoService
import com.bragastudio.mobile.network.sharing.LinkFeatures
import com.bragastudio.mobile.network.sharing.LutContentValidator
import com.bragastudio.mobile.network.sharing.LutLibraryService
import com.bragastudio.mobile.network.sharing.MediaLibraryService
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Rotas do Link sobre `testApplication` (sem Netty): 401 sem token, 400 em path inválido,
 * 413 em corpos grandes, pareamento e downloads com Range.
 */
class LinkServerRoutesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_000_000L
    private lateinit var auth: LinkAuthManager
    private lateinit var media: MediaLibraryService
    private lateinit var notifier: TransferNotifier
    private lateinit var telemetry: LinkTelemetry
    private lateinit var luts: LutLibraryService
    private lateinit var deps: LinkModuleDeps
    private lateinit var ext: File
    private lateinit var deviceInfo: DeviceInfoService
    private var deviceInfoResponse = DeviceInfoResponse(
        deviceName = "Teste", deviceModel = "Modelo", appVersion = "1.0",
        batteryLevel = 80, totalStorageBytes = 100, freeStorageBytes = 50, isCharging = false,
    )

    /** Resposta do validador de conteúdo de LUT (null = LUT válida) e o que ele recebeu. */
    private var lutProblem: String? = null
    private var lutValidatorThrows = false
    private val validated = mutableListOf<ByteArray>()

    @Before
    fun setUp() {
        mockAndroidLog()
        auth = LinkAuthManager(FakeAuthStore(), { now }, SecureRandom())
        media = mockk()
        notifier = mockk(relaxed = true)
        telemetry = LinkTelemetry()

        val context = mockk<Context>()
        ext = tmp.newFolder("ext")
        every { context.getExternalFilesDir(null) } returns ext
        luts = LutLibraryService(context)

        deviceInfo = mockk()
        every { deviceInfo.getDeviceInfo() } answers { deviceInfoResponse }
        coEvery { media.getMediaList() } returns emptyList()

        deps = buildDeps()
    }

    private fun buildDeps() = LinkModuleDeps(
        auth = auth,
        deviceInfo = deviceInfo,
        media = media,
        luts = luts,
        lutValidator = LutContentValidator { bytes ->
            validated += bytes
            if (lutValidatorThrows) throw IllegalStateException("parser quebrou")
            lutProblem
        },
        notifier = notifier,
        telemetry = telemetry,
        currentState = { LinkState() },
        wsClients = MutableStateFlow(0),
        lutMaxUploadBytes = 1024,
    )

    @After
    fun tearDown() {
        unmockAndroidLog()
    }

    private fun withServer(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { linkModule(deps) }
        block()
    }

    /** Pareia um cliente e devolve o token. */
    private fun pairClient(address: String = "localhost"): String {
        val req = auth.createRequest("cli", "Cliente", address)!!
        auth.approve(req.id)
        return auth.pollRequest(req.id)!!.token!!
    }

    // ---- 401 --------------------------------------------------------------------------

    @Test
    fun `rotas protegidas retornam 401 sem token ou com token invalido`() = withServer {
        for (path in listOf("/api/media", "/api/luts", "/api/media/x/download", "/api/media/x/thumbnail")) {
            assertEquals(path, HttpStatusCode.Unauthorized, client.get(path).status)
        }
        assertEquals(HttpStatusCode.Unauthorized, client.delete("/api/media/x").status)
        assertEquals(HttpStatusCode.Unauthorized, client.delete("/api/luts/a.cube").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/luts/upload").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/media") {
                header(HttpHeaders.Authorization, "Bearer token-errado")
            }.status,
        )
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/media?token=token-errado").status)
    }

    @Test
    fun `token valido por header ou query libera a rota`() = withServer {
        val token = pairClient()
        assertEquals(
            HttpStatusCode.OK,
            client.get("/api/media") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }.status,
        )
        assertEquals(HttpStatusCode.OK, client.get("/api/media?token=$token").status)
    }

    @Test
    fun `token revogado volta a ser 401`() = withServer {
        val token = pairClient()
        assertEquals(HttpStatusCode.OK, client.get("/api/media?token=$token").status)
        auth.revoke("cli")
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/media?token=$token").status)
    }

    @Test
    fun `dashboard e discovery sao publicos mas discovery sem token e minimo`() = withServer {
        assertEquals(HttpStatusCode.OK, client.get("/").status)

        val minimal = client.get("/api/discovery/info")
        assertEquals(HttpStatusCode.OK, minimal.status)
        assertTrue(minimal.headers[HttpHeaders.ContentType]!!.startsWith(ContentType.Application.Json.toString()))
        val text = minimal.bodyAsText()
        assertTrue(text.contains("authRequired"))
        assertTrue("sem token nao pode vazar bateria/armazenamento", !text.contains("batteryLevel") && !text.contains("StorageBytes"))

        val token = pairClient()
        val full = client.get("/api/discovery/info?token=$token").bodyAsText()
        assertTrue(full.contains("batteryLevel"))
    }

    // ---- 400 / 404 ---------------------------------------------------------------------

    @Test
    fun `path de LUT invalido retorna 400`() = withServer {
        val token = pairClient()
        suspend fun del(path: String) = client.delete("/api/luts/$path") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.status
        assertEquals(HttpStatusCode.BadRequest, del("notacube.txt"))
        assertEquals(HttpStatusCode.BadRequest, del("a%5Cb.cube")) // barra invertida
        assertEquals(HttpStatusCode.BadRequest, del("a/b/c/d/e.cube")) // profundidade
        // caminho valido que nao existe: 404, nao 400
        assertEquals(HttpStatusCode.NotFound, del("nao-existe.cube"))
    }

    @Test
    fun `upload com relativePath invalido retorna 400`() = withServer {
        val token = pairClient()
        val r = client.post("/api/luts/upload") {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("relativePath", "../evil.cube")
                        append(
                            "file", "LUT_3D_SIZE 2".toByteArray(),
                            Headers.build {
                                append(HttpHeaders.ContentDisposition, "filename=\"evil.cube\"")
                            },
                        )
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.BadRequest, r.status)
    }

    @Test
    fun `upload sem arquivo retorna 400`() = withServer {
        val token = pairClient()
        val r = client.post("/api/luts/upload") {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(MultiPartFormDataContent(formData { append("relativePath", "a.cube") }))
        }
        assertEquals(HttpStatusCode.BadRequest, r.status)
    }

    @Test
    fun `upload valido grava e notifica`() = withServer {
        val token = pairClient()
        val r = client.post("/api/luts/upload") {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("relativePath", "cinema/a.cube")
                        append(
                            "file", "LUT_3D_SIZE 2".toByteArray(),
                            Headers.build {
                                append(HttpHeaders.ContentDisposition, "filename=\"a.cube\"")
                            },
                        )
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("cinema/a.cube", luts.getLutsList().single().relativePath)
        verify { notifier.notifyLutsSynced(1) }
    }

    private suspend fun ApplicationTestBuilder.uploadLut(token: String, relativePath: String, content: ByteArray) = client.post("/api/luts/upload") {
        header(HttpHeaders.Authorization, "Bearer $token")
        setBody(
            MultiPartFormDataContent(
                formData {
                    append("relativePath", relativePath)
                    append(
                        "file", content,
                        Headers.build {
                            append(HttpHeaders.ContentDisposition, "filename=\"${relativePath.substringAfterLast('/')}\"")
                        },
                    )
                },
            ),
        )
    }

    @Test
    fun `upload valida o conteudo com o validador antes de gravar`() = withServer {
        val token = pairClient()
        val content = "LUT_3D_SIZE 2\n".toByteArray()
        assertEquals(HttpStatusCode.OK, uploadLut(token, "a.cube", content).status)
        assertEquals(content.toList(), validated.single().toList())
    }

    @Test
    fun `upload de LUT invalida retorna 400 Invalid LUT sem gravar nem notificar`() = withServer {
        val token = pairClient()
        lutProblem = "LUT 1D não é suportada."
        val r = uploadLut(token, "cinema/um-d.cube", "LUT_1D_SIZE 2".toByteArray())
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertEquals("Invalid LUT", r.bodyAsText())
        assertTrue(luts.getLutsList().isEmpty())
        assertTrue(File(ext, "luts").walkTopDown().none { it.isFile })
        verify(exactly = 0) { notifier.notifyLutsSynced(any()) }
    }

    @Test
    fun `falha do validador tambem recusa o upload com 400`() = withServer {
        val token = pairClient()
        lutValidatorThrows = true
        val r = uploadLut(token, "a.cube", "qualquer".toByteArray())
        assertEquals(HttpStatusCode.BadRequest, r.status)
        assertEquals("Invalid LUT", r.bodyAsText())
        assertTrue(luts.getLutsList().isEmpty())
    }

    @Test
    fun `upload com caminho invalido nem chega ao validador`() = withServer {
        val token = pairClient()
        assertEquals(HttpStatusCode.BadRequest, uploadLut(token, "../fora.cube", "x".toByteArray()).status)
        assertTrue(validated.isEmpty())
    }

    // ---- GET /api/luts/{path...} (R2) ----------------------------------------------------------

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `download de LUT exige token`() = withServer {
        luts.saveLut("a.cube", "LUT_3D_SIZE 2".toByteArray())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/luts/a.cube").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/luts/a.cube") { header(HttpHeaders.Authorization, "Bearer token-errado") }.status,
        )
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/luts/a.cube?token=token-errado").status)
    }

    @Test
    fun `download de LUT devolve o cube inteiro e o hash da lista confere`() = withServer {
        val content = ByteArray(300) { (it % 251).toByte() }
        assertTrue(luts.saveLut("cinema/film/look.cube", content))
        val token = pairClient()

        val r = client.get("/api/luts/cinema/film/look.cube") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("bytes", r.headers[HttpHeaders.AcceptRanges])
        val body = r.body<ByteArray>()
        assertEquals(content.toList(), body.toList())

        val listed = luts.getLutsList().single()
        assertEquals("cinema/film/look.cube", listed.relativePath)
        assertEquals(listed.hash, sha256(body))
        // baixar LUT não é "gravação copiada"
        verify(exactly = 0) { notifier.notifyRecordingsCopied(any()) }
    }

    @Test
    fun `download de LUT aceita Range e token por query`() = withServer {
        val content = ByteArray(100) { it.toByte() }
        luts.saveLut("look.cube", content)
        val token = pairClient()

        val meio = client.get("/api/luts/look.cube?token=$token") { header(HttpHeaders.Range, "bytes=10-19") }
        assertEquals(HttpStatusCode.PartialContent, meio.status)
        assertEquals("bytes 10-19/100", meio.headers[HttpHeaders.ContentRange])
        assertEquals(content.copyOfRange(10, 20).toList(), meio.body<ByteArray>().toList())

        val fora = client.get("/api/luts/look.cube?token=$token") { header(HttpHeaders.Range, "bytes=500-600") }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, fora.status)
    }

    @Test
    fun `download de LUT com path invalido retorna 400 e inexistente 404`() = withServer {
        // arquivo FORA de luts/: nunca pode ser servido por travessia
        File(ext, "segredo.cube").writeText("segredo")
        val token = pairClient()
        suspend fun get(path: String) = client.get("/api/luts/$path") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        for (bad in listOf("notacube.txt", "a%5Cb.cube", "a/b/c/d/e.cube", "..%2Fsegredo.cube", "%2E%2E/segredo.cube", "a%00.cube")) {
            val r = get(bad)
            assertEquals(bad, HttpStatusCode.BadRequest, r.status)
            assertEquals(bad, "Invalid path", r.bodyAsText())
        }
        assertEquals(HttpStatusCode.NotFound, get("nao-existe.cube").status)
        assertEquals(HttpStatusCode.NotFound, get("cinema/nao-existe.cube").status)
    }

    @Test
    fun `lista de LUTs continua em GET api luts com a rota de download presente`() = withServer {
        luts.saveLut("cinema/a.cube", "LUT_3D_SIZE 2".toByteArray())
        val token = pairClient()
        val r = client.get("/api/luts") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.headers[HttpHeaders.ContentType]!!.startsWith(ContentType.Application.Json.toString()))
        val item = kotlinx.serialization.json.Json.parseToJsonElement(r.bodyAsText()).jsonArray.single().jsonObject
        assertEquals("cinema/a.cube", item["relativePath"]!!.jsonPrimitive.content)
        assertEquals(64, item["hash"]!!.jsonPrimitive.content.length)
    }

    // ---- 413 ---------------------------------------------------------------------------

    @Test
    fun `upload acima do limite retorna 413`() = withServer {
        val token = pairClient()
        val r = client.post("/api/luts/upload") {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("relativePath", "grande.cube")
                        append(
                            "file", ByteArray(4096),
                            Headers.build {
                                append(HttpHeaders.ContentDisposition, "filename=\"grande.cube\"")
                            },
                        )
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, r.status)
        assertTrue(luts.getLutsList().isEmpty())
    }

    @Test
    fun `pair request grande demais retorna 413`() = withServer {
        val r = client.post("/api/pair/request") {
            contentType(ContentType.Application.Json)
            setBody("{\"clientId\":\"x\",\"clientName\":\"" + "n".repeat(3000) + "\"}")
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, r.status)
    }

    // ---- Pareamento --------------------------------------------------------------------

    @Test
    fun `pair request invalido retorna 400 e pedido duplicado 429`() = withServer {
        val bad = client.post("/api/pair/request") {
            contentType(ContentType.Application.Json)
            setBody("isto nao e json")
        }
        assertEquals(HttpStatusCode.BadRequest, bad.status)

        val body = "{\"clientId\":\"abc\",\"clientName\":\"OBS\"}"
        val first = client.post("/api/pair/request") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, first.status)
        val second = client.post("/api/pair/request") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.TooManyRequests, second.status)
    }

    @Test
    fun `fluxo completo de pareamento entrega o token uma vez`() = withServer {
        val resp = client.post("/api/pair/request") {
            contentType(ContentType.Application.Json)
            setBody("{\"clientId\":\"abc\",\"clientName\":\"OBS\"}")
        }
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(resp.bodyAsText()).jsonObject
        val id = obj["requestId"]!!.jsonPrimitive.content
        assertEquals(4, obj["code"]!!.jsonPrimitive.content.length)

        val pending = kotlinx.serialization.json.Json.parseToJsonElement(client.get("/api/pair/status/$id").bodyAsText()).jsonObject
        assertEquals("PENDING", pending["state"]!!.jsonPrimitive.content)
        assertTrue(!pending.containsKey("token"))

        auth.approve(id)
        val approved = kotlinx.serialization.json.Json.parseToJsonElement(client.get("/api/pair/status/$id").bodyAsText()).jsonObject
        assertEquals("APPROVED", approved["state"]!!.jsonPrimitive.content)
        val token = approved["token"]!!.jsonPrimitive.content

        val again = kotlinx.serialization.json.Json.parseToJsonElement(client.get("/api/pair/status/$id").bodyAsText()).jsonObject
        assertTrue("o token so pode ser lido uma vez", !again.containsKey("token"))

        assertEquals(HttpStatusCode.OK, client.get("/api/media?token=$token").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/pair/status/inexistente").status)
    }

    // ---- Downloads com Range -------------------------------------------------------------

    private fun fakeVideo(): File = tmp.newFile("take.mp4").also { f ->
        f.writeBytes(ByteArray(100) { it.toByte() })
        coEvery { media.getMediaFile("rec1") } returns f
        coEvery { media.getMediaFile("naoexiste") } returns null
    }

    @Test
    fun `download completo responde 200 com Accept-Ranges e notifica ao final`() = withServer {
        val file = fakeVideo()
        val token = pairClient()
        val r = client.get("/api/media/rec1/download?token=$token")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("bytes", r.headers[HttpHeaders.AcceptRanges])
        assertEquals(file.readBytes().toList(), r.body<ByteArray>().toList())
        verify(exactly = 1) { notifier.notifyRecordingsCopied("take.mp4") }
    }

    @Test
    fun `download parcial responde 206 e so notifica quando chega ao fim`() = withServer {
        val file = fakeVideo()
        val token = pairClient()

        val meio = client.get("/api/media/rec1/download?token=$token") { header(HttpHeaders.Range, "bytes=10-19") }
        assertEquals(HttpStatusCode.PartialContent, meio.status)
        assertEquals("bytes 10-19/100", meio.headers[HttpHeaders.ContentRange])
        assertEquals(file.readBytes().copyOfRange(10, 20).toList(), meio.body<ByteArray>().toList())
        verify(exactly = 0) { notifier.notifyRecordingsCopied(any()) }

        // retomada ate o ultimo byte: notifica uma vez
        val fim = client.get("/api/media/rec1/download?token=$token") { header(HttpHeaders.Range, "bytes=90-") }
        assertEquals(HttpStatusCode.PartialContent, fim.status)
        assertEquals("bytes 90-99/100", fim.headers[HttpHeaders.ContentRange])
        assertEquals(10, fim.body<ByteArray>().size)
        verify(exactly = 1) { notifier.notifyRecordingsCopied("take.mp4") }
    }

    @Test
    fun `range fora do arquivo retorna 416 e id inexistente 404`() = withServer {
        fakeVideo()
        val token = pairClient()
        val r = client.get("/api/media/rec1/download?token=$token") { header(HttpHeaders.Range, "bytes=500-600") }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, r.status)
        assertEquals("bytes */100", r.headers[HttpHeaders.ContentRange])
        assertEquals(HttpStatusCode.NotFound, client.get("/api/media/naoexiste/download?token=$token").status)
        verify(exactly = 0) { notifier.notifyRecordingsCopied(any()) }
    }

    // ---- GET /api/media: LUT do take (R4) e dimensões --------------------------------------------

    private fun recording(
        id: String,
        resolution: String = "1080p",
        status: String = "COMPLETED",
        lutRelativePath: String? = null,
        lutSha256: String? = null,
        lutName: String? = null,
        lutIntensity: Float? = null,
    ) = RecordingEntity(
        id = id, fileName = "$id.mp4", filePath = "/x/$id.mp4", thumbnailPath = "",
        durationMs = 2_500, sizeBytes = 1_000, resolution = resolution, frameRate = 30, codec = "H.265",
        bitrate = 50, audioCodec = "AAC", audioSampleRate = 48_000, createdAt = 0L, status = status,
        lutRelativePath = lutRelativePath, lutSha256 = lutSha256, lutName = lutName, lutIntensity = lutIntensity,
    )

    /** Liga o servidor a um MediaLibraryService de verdade sobre estas linhas do Room. */
    private fun serveRecordings(vararg rows: RecordingEntity) {
        val repo = mockk<RecordingRepository>()
        every { repo.getAllRecordings() } returns flowOf(rows.toList())
        media = MediaLibraryService(repo)
        deps = buildDeps()
    }

    private suspend fun ApplicationTestBuilder.mediaById(token: String): Map<String, JsonObject> {
        val r = client.get("/api/media") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, r.status)
        return kotlinx.serialization.json.Json.parseToJsonElement(r.bodyAsText()).jsonArray
            .associate { it.jsonObject["id"]!!.jsonPrimitive.content to it.jsonObject }
    }

    @Test
    fun `media traz a LUT do take e null para gravacao sem LUT ou antiga`() {
        val hash = "ab".repeat(32)
        serveRecordings(
            recording("com-lut", lutRelativePath = "cinema/look.cube", lutSha256 = hash, lutName = "cinema / look", lutIntensity = 0.75f),
            recording("sem-lut"),
            recording("gravando", status = "IN_PROGRESS", lutName = "x", lutIntensity = 1f),
        )
        withServer {
            val items = mediaById(pairClient())
            assertEquals(setOf("com-lut", "sem-lut"), items.keys) // só gravações concluídas

            val lut = items.getValue("com-lut")["lut"]!!.jsonObject
            assertEquals("cinema/look.cube", lut["relativePath"]!!.jsonPrimitive.content)
            assertEquals("cinema / look", lut["name"]!!.jsonPrimitive.content)
            assertEquals(hash, lut["hash"]!!.jsonPrimitive.content)
            assertEquals(0.75f, lut["intensity"]!!.jsonPrimitive.float)
            assertEquals(setOf("relativePath", "name", "hash", "intensity"), lut.keys)

            // o campo existe e vem explicitamente null
            val semLut = items.getValue("sem-lut")
            assertTrue(semLut.containsKey("lut"))
            assertEquals(JsonNull, semLut["lut"])
        }
    }

    @Test
    fun `media com LUT embutida ou hash pendente usa string vazia`() {
        serveRecordings(
            recording("embutida", lutName = "Rec709", lutIntensity = 0.5f),
            recording("sem-hash", lutRelativePath = "a.cube", lutName = "A", lutIntensity = 1f),
        )
        withServer {
            val items = mediaById(pairClient())
            val embutida = items.getValue("embutida")["lut"]!!.jsonObject
            assertEquals("", embutida["relativePath"]!!.jsonPrimitive.content)
            assertEquals("", embutida["hash"]!!.jsonPrimitive.content)
            assertEquals("Rec709", embutida["name"]!!.jsonPrimitive.content)
            assertEquals(0.5f, embutida["intensity"]!!.jsonPrimitive.float)

            val semHash = items.getValue("sem-hash")["lut"]!!.jsonObject
            assertEquals("a.cube", semHash["relativePath"]!!.jsonPrimitive.content)
            assertEquals("", semHash["hash"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `media calcula largura e altura a partir do rotulo da resolucao`() {
        serveRecordings(
            recording("r1080", resolution = "1080p"),
            recording("r1440", resolution = "1440p"),
            recording("r4k", resolution = "4K"),
            recording("r720", resolution = "720p"),
            recording("retrato", resolution = "1080x1920"),
            recording("desconhecida", resolution = "—"),
        )
        withServer {
            val items = mediaById(pairClient())
            fun size(id: String) = items.getValue(id).let { it["width"]!!.jsonPrimitive.int to it["height"]!!.jsonPrimitive.int }
            assertEquals(1920 to 1080, size("r1080"))
            assertEquals(2560 to 1440, size("r1440"))
            assertEquals(3840 to 2160, size("r4k"))
            assertEquals(1280 to 720, size("r720"))
            assertEquals(1080 to 1920, size("retrato"))
            assertEquals(1920 to 1080, size("desconhecida")) // padrão anterior
        }
    }

    // ---- features em /api/discovery/info ----------------------------------------------------------

    @Test
    fun `discovery completo anuncia features e o minimo nao`() = withServer {
        deviceInfoResponse = deviceInfoResponse.copy(features = LinkFeatures.ALL)
        val token = pairClient()

        val full = kotlinx.serialization.json.Json.parseToJsonElement(
            client.get("/api/discovery/info?token=$token").bodyAsText(),
        ).jsonObject
        assertEquals(
            listOf("lut-download", "recording-lut"),
            full["features"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // sem token: continua só { deviceName, deviceModel, appVersion, authRequired }
        val minimal = kotlinx.serialization.json.Json.parseToJsonElement(client.get("/api/discovery/info").bodyAsText()).jsonObject
        assertEquals(setOf("deviceName", "deviceModel", "appVersion", "authRequired"), minimal.keys)
        assertFalse(minimal.containsKey("features"))
    }

    @Test
    fun `discovery de app sem features serializa lista vazia`() = withServer {
        val full = kotlinx.serialization.json.Json.parseToJsonElement(
            client.get("/api/discovery/info?token=${pairClient()}").bodyAsText(),
        ).jsonObject
        assertEquals(0, full["features"]!!.jsonArray.size)
    }
}
