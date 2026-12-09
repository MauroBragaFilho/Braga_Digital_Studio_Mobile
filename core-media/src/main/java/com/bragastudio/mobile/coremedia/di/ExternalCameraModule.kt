package com.bragastudio.mobile.coremedia.di

import android.content.Context
import com.bragastudio.mobile.camera.api.CameraDriverFactory
import com.bragastudio.mobile.camera.api.CameraDriverLoader
import com.bragastudio.mobile.camera.api.CameraDriverMatcher
import com.bragastudio.mobile.camera.usb.UsbCameraAccess
import com.bragastudio.mobile.camera.usb.UsbCameraHost
import com.bragastudio.mobile.camera.usb.UsbPermissionBroker
import com.bragastudio.mobile.core.domain.VideoSources
import com.bragastudio.mobile.corecapture.device.Camera2Device
import com.bragastudio.mobile.corecapture.device.SonyRemoteCaptureDevice
import com.bragastudio.mobile.corecapture.device.UvcCaptureDevice
import com.bragastudio.mobile.coremedia.external.ExternalCameraCaptureDevice
import com.bragastudio.mobile.coremedia.external.ExternalCameraConnector
import com.bragastudio.mobile.coremedia.external.ExternalCameraHub
import com.bragastudio.mobile.coremedia.external.LiveViewSinkFactory
import com.bragastudio.mobile.coremedia.external.VideoSourceEntry
import com.bragastudio.mobile.coremedia.external.VideoSourceRegistry
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import javax.inject.Singleton

/**
 * Câmeras externas por USB. Os drivers entram de fora: um módulo (no `:app`) contribui
 * `@Provides @IntoSet CameraDriverFactory`; carregadores neutros (`CameraDriverLoader`, ex.: ServiceLoader)
 * também podem somar drivers. Este módulo não conhece marca nenhuma.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ExternalCameraModule {

    @Multibinds
    abstract fun driverFactories(): Set<CameraDriverFactory>

    @Multibinds
    abstract fun driverLoaders(): Set<CameraDriverLoader>

    @Binds
    abstract fun connector(hub: ExternalCameraHub): ExternalCameraConnector

    companion object {
        @Provides
        @Singleton
        fun permissionBroker(@ApplicationContext context: Context): UsbPermissionBroker = UsbPermissionBroker(context)

        @Provides
        @Singleton
        fun usbCameraAccess(@ApplicationContext context: Context, broker: UsbPermissionBroker): UsbCameraAccess = UsbCameraHost(context, broker)

        @Provides
        @Singleton
        fun drivers(
            factories: Set<@JvmSuppressWildcards CameraDriverFactory>,
            loaders: Set<@JvmSuppressWildcards CameraDriverLoader>,
        ): List<@JvmSuppressWildcards CameraDriverFactory> = CameraDriverMatcher.merge(
            factories.sortedBy { it.id },
            loaders.flatMap { loader -> runCatching { loader.load() }.getOrDefault(emptyList()) },
        )

        @Provides
        @Singleton
        fun hub(usb: UsbCameraAccess, drivers: List<@JvmSuppressWildcards CameraDriverFactory>): ExternalCameraHub = ExternalCameraHub(usb, drivers)

        @Provides
        @Singleton
        fun liveViewSinkFactory(): LiveViewSinkFactory = LiveViewSinkFactory.Mjpeg

        @Provides
        @Singleton
        fun externalCaptureDevice(connector: ExternalCameraConnector, sinkFactory: LiveViewSinkFactory): ExternalCameraCaptureDevice = ExternalCameraCaptureDevice(connector, sinkFactory)

        @Provides
        @Singleton
        fun videoSourceRegistry(
            camera2: Camera2Device,
            uvc: UvcCaptureDevice,
            sonyWifi: SonyRemoteCaptureDevice,
            external: ExternalCameraCaptureDevice,
            drivers: List<@JvmSuppressWildcards CameraDriverFactory>,
        ): VideoSourceRegistry = VideoSourceRegistry(
            entries = listOf(
                VideoSourceEntry(VideoSources.CAMERA, "Câmera", camera2),
                VideoSourceEntry(VideoSources.USB, "USB", uvc),
                VideoSourceEntry(VideoSources.EXTERNAL, "USB PTP", external),
                VideoSourceEntry(VideoSources.SONY, "Sony", sonyWifi),
            ),
            drivers = drivers,
        )
    }
}
