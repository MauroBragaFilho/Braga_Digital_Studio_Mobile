package com.bragastudio.mobile.camera

import com.bragastudio.mobile.camera.api.CameraDriverFactory
import com.bragastudio.mobile.camera.driver.sony.SonyPtpDriverFactory
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/**
 * Drivers de câmera por USB incluídos neste build. Cada marca é um módulo `:camera-driver-*` que só
 * depende de `:camera-api` e `:camera-usb`; o app é o único que os conhece e os entrega ao
 * `ExternalCameraModule` (core-media) por aqui. Um driver novo = um `@Provides @IntoSet` a mais.
 */
@Module
@InstallIn(SingletonComponent::class)
object CameraDriversModule {

    @Provides
    @IntoSet
    fun sonyPtp(): CameraDriverFactory = SonyPtpDriverFactory()
}
