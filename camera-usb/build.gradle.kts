// Host USB das câmeras externas, sem marca: porteiro de permissão, transporte bulk/interrupção,
// pilha PTP genérica e escrita de MJPEG na Surface. Os drivers de cada marca dependem daqui.
plugins {
    id("bdsm.android.library")
    id("bdsm.android.test")
}

android {
    namespace = "com.bragastudio.mobile.camera.usb"
}

dependencies {
    api(project(":camera-api"))

    implementation(libs.kotlinx.coroutines.android)
}
