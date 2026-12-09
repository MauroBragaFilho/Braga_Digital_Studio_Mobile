package com.bragastudio.mobile.camera.api

import java.util.ServiceLoader

/**
 * Porta de entrada de um driver de câmera. Cada marca contribui uma fábrica; o app não conhece marca.
 * A fábrica só olha o [UsbDeviceInfo] para decidir se serve e abre o driver sobre um [UsbPipe] que o host
 * já autorizou (o driver nunca pede permissão USB).
 */
interface CameraDriverFactory {
    /** Identificador estável do driver, ex.: "sony-ptp". */
    val id: String

    /** Marca exibida ao usuário, ex.: "Sony". */
    val brand: String

    /** 0 = não serve; maior = mais específico (VID e PID > VID > só a classe da interface). */
    fun match(device: UsbDeviceInfo): Int

    /** Interface que o host reivindica antes de abrir o driver; null = nenhuma serve. */
    fun interfaceFor(device: UsbDeviceInfo): UsbInterfaceInfo? = device.firstPtpInterface()

    /**
     * Abre o driver: handshake, sessão e primeira leitura de propriedades. Lança em falha; o host fecha o
     * canal. O driver devolvido é dono do canal a partir daqui ([CameraControlDriver.close] o fecha).
     */
    suspend fun open(device: UsbDeviceInfo, pipe: UsbPipe): CameraControlDriver
}

/**
 * Fonte de fábricas que não depende do Hilt: módulos sob demanda ou APKs de driver não atravessam o grafo
 * do Hilt do app, então a descoberta também aceita listas e o [ServiceLoader].
 */
fun interface CameraDriverLoader {
    fun load(): List<CameraDriverFactory>
}

/** Fábricas declaradas em `META-INF/services/com.bragastudio.mobile.camera.api.CameraDriverFactory`. */
object ServiceLoaderCameraDriverLoader : CameraDriverLoader {
    override fun load(): List<CameraDriverFactory> = runCatching {
        ServiceLoader.load(CameraDriverFactory::class.java, CameraDriverFactory::class.java.classLoader).toList()
    }.getOrDefault(emptyList())
}

/** Regras puras de escolha de driver. */
object CameraDriverMatcher {

    /** Junta fábricas de várias origens, sem repetir o mesmo [CameraDriverFactory.id] (vale a primeira). */
    fun merge(vararg sources: Collection<CameraDriverFactory>): List<CameraDriverFactory> = sources.flatMap { it }.distinctBy { it.id }

    /** A fábrica de maior nota para o dispositivo (nota > 0); no empate, a de menor id. */
    fun best(device: UsbDeviceInfo, factories: Collection<CameraDriverFactory>): CameraDriverFactory? = factories
        .map { it to runCatching { it.match(device) }.getOrDefault(0) }
        .filter { (_, score) -> score > 0 }
        .sortedWith(compareByDescending<Pair<CameraDriverFactory, Int>> { it.second }.thenBy { it.first.id })
        .firstOrNull()
        ?.first
}
