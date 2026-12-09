package com.bragastudio.mobile.network.sharing

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.Serializable

@Serializable
data class LutItemDto(
    val name: String,
    val relativePath: String,
    val size: Long,
    val hash: String,
)

@Serializable
data class LutSyncConflict(
    val relativePath: String,
    val existingHash: String,
    val newHash: String,
)

@Singleton
class LutLibraryService @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val lutsDir by lazy {
        // Mesmo diretório usado pelo restante do app; sem armazenamento externo cai no interno
        // (nunca num caminho relativo ao diretório de trabalho).
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "luts")
        if (!dir.exists()) dir.mkdirs()
        dir
    }

    private val lutsRoot by lazy { lutsDir.canonicalFile }

    /**
     * Hash já calculado de cada .cube, válido enquanto tamanho e `lastModified` do arquivo forem
     * os mesmos de quando foi calculado (arquivo trocado → recalcula). Alimentado pelos cálculos
     * deste serviço e pelo índice do Room ([rememberHash], em `syncLutsFromDisk`), para que
     * `GET /api/luts` não releia todos os .cube a cada chamada.
     */
    private val hashCache = ConcurrentHashMap<String, CachedHash>()

    private class CachedHash(val length: Long, val lastModified: Long, val sha256: String)

    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Emite após um upload ou exclusão BEM-SUCEDIDO via Link (L3). Quem mantém o índice
     * de LUTs (Room) reage a este evento para sincronizar sem depender de abrir a tela.
     */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    /**
     * Resolve [rel] dentro de `luts/` de forma segura: rejeita caminhos absolutos,
     * `..`, `.`, segmentos vazios, barra invertida, caracteres de controle (inclui NUL)
     * e extensões diferentes de `.cube`. Retorna null se o caminho for inválido.
     */
    fun resolveSafe(rel: String): File? {
        if (rel.isBlank() || rel.length > 255 || rel.startsWith("/")) return null
        if (rel.any { it == '\\' || it.isISOControl() }) return null
        val seg = rel.split('/')
        if (seg.size > 4 || seg.any { it.isEmpty() || it == "." || it == ".." }) return null
        return try {
            val f = File(lutsRoot, rel).canonicalFile
            if (f == lutsRoot || !f.toPath().startsWith(lutsRoot.toPath()) ||
                !f.extension.equals("cube", ignoreCase = true)
            ) {
                return null
            }
            // canonicalFile nem sempre segue symlink de diretório quando o arquivo ainda não existe
            // (ex.: Windows): resolve o ancestral existente mais próximo com toRealPath().
            var existing: File? = f
            while (existing != null && !existing.exists()) existing = existing.parentFile
            val real = existing?.toPath()?.toRealPath() ?: return null
            if (!real.startsWith(lutsRoot.toPath().toRealPath())) return null
            f
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    fun getLutsList(): List<LutItemDto> {
        val result = mutableListOf<LutItemDto>()
        val seen = HashSet<String>()
        lutsDir.walkTopDown().forEach { file ->
            if (file.isFile && file.extension.equals("cube", ignoreCase = true)) {
                val relative = file.relativeTo(lutsDir).path.replace('\\', '/')
                seen += cacheKey(file)
                result.add(
                    LutItemDto(
                        name = file.name,
                        relativePath = relative,
                        size = file.length(),
                        hash = sha256Of(file),
                    ),
                )
            }
        }
        // Arquivos que sumiram (apagados pela tela de LUTs, por exemplo) saem do cache.
        hashCache.keys.retainAll(seen)
        return result
    }

    /**
     * SHA-256 (hex minúsculo) do conteúdo de [file], reaproveitando o cache quando tamanho e
     * `lastModified` não mudaram. Devolve "" se o arquivo não puder ser lido (nada é guardado).
     * Lê o arquivo inteiro na falta de cache: não chamar na thread de gravação/UI.
     */
    fun sha256Of(file: File): String {
        val key = cacheKey(file)
        val length = file.length()
        val lastModified = file.lastModified()
        hashCache[key]?.let { if (it.length == length && it.lastModified == lastModified) return it.sha256 }
        val hash = computeHash(file)
        // Guarda com o retrato tirado ANTES da leitura: se o arquivo mudar no meio, o retrato
        // não bate mais na próxima consulta e o hash é recalculado.
        if (hash.isNotEmpty() && length > 0L) hashCache[key] = CachedHash(length, lastModified, hash)
        return hash
    }

    /**
     * Registra um hash já conhecido (ex.: `lut_table.checksumSha256`) para [file], valendo só
     * enquanto o arquivo tiver exatamente [length] bytes e [lastModified]. Hash fora do formato
     * SHA-256 hex é ignorado.
     */
    fun rememberHash(file: File, length: Long, lastModified: Long, sha256: String) {
        if (length <= 0L || !SHA256_HEX.matches(sha256)) return
        hashCache[cacheKey(file)] = CachedHash(length, lastModified, sha256)
    }

    private fun cacheKey(file: File): String = try {
        file.canonicalPath
    } catch (e: IOException) {
        file.absolutePath
    }

    fun deleteLut(relativePath: String): Boolean {
        val file = resolveSafe(relativePath) ?: return false
        if (file.exists() && file.isFile) {
            val deleted = file.delete()
            if (deleted) hashCache.remove(cacheKey(file))
            // Limpa pastas vazias que sobraram (sem nunca remover a raiz `luts/`).
            var parent = file.parentFile
            while (parent != null && parent.path != lutsRoot.path && parent.isDirectory && (parent.listFiles()?.isEmpty() == true)) {
                parent.delete()
                parent = parent.parentFile
            }
            if (deleted) _changes.tryEmit(Unit)
            return deleted
        }
        return false
    }

    /**
     * Checks if a LUT already exists and if there is a conflict.
     * Returns null if it's safe to upload, or a LutSyncConflict if a different file exists.
     */
    fun checkConflict(relativePath: String, newHash: String): LutSyncConflict? {
        val file = resolveSafe(relativePath) ?: return null
        if (file.exists() && file.isFile) {
            val existingHash = sha256Of(file)
            if (existingHash != newHash) {
                return LutSyncConflict(relativePath, existingHash, newHash)
            }
        }
        return null
    }

    /**
     * Saves the LUT file. Assumes conflict check was already resolved by the client.
     * [sha256], se informado, é o hash de [content] já calculado por quem chamou (evita refazer).
     */
    fun saveLut(relativePath: String, content: ByteArray, sha256: String? = null): Boolean {
        val file = resolveSafe(relativePath) ?: return false
        file.parentFile?.mkdirs()
        // Grava num temporário e renomeia: um upload interrompido nunca deixa uma LUT pela metade.
        // Temporário exclusivo desta chamada: dois uploads simultâneos do mesmo caminho (dois PCs)
        // nunca escrevem no mesmo arquivo.
        val tmp = File(file.parentFile, file.name + "." + UUID.randomUUID() + ".part")
        return try {
            tmp.writeBytes(content)
            // Retrato do arquivo que ESTA chamada gravou (o rename preserva tamanho e data): se outro
            // upload trocar o arquivo logo depois, o retrato não bate e o hash é recalculado.
            val length = tmp.length()
            val lastModified = tmp.lastModified()
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) throw IOException("rename falhou")
            hashCache.remove(cacheKey(file))
            if (sha256 != null) rememberHash(file, length, lastModified, sha256)
            _changes.tryEmit(Unit)
            true
        } catch (e: Exception) {
            Log.w("LutLibrary", "Falha ao salvar LUT: ${e.message}")
            tmp.delete()
            false
        }
    }

    fun getLutFile(relativePath: String): File? {
        val file = resolveSafe(relativePath) ?: return null
        return if (file.exists() && file.isFile) file else null
    }

    private fun computeHash(file: File): String = try {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        ""
    }

    private companion object {
        val SHA256_HEX = Regex("^[0-9a-f]{64}$")
    }
}
