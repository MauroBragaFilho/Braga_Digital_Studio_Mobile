// Driver Sony por USB (PTP + extensões SDIO do modo "PC Remote"). Depende só do contrato
// (:camera-api) e do host USB genérico (:camera-usb); nunca de core-media, core-network ou feature-*.
plugins {
    id("bdsm.android.library")
    id("bdsm.android.test")
}

android {
    namespace = "com.bragastudio.mobile.camera.driver.sony"
}

dependencies {
    implementation(project(":camera-api"))
    implementation(project(":camera-usb"))

    implementation(libs.kotlinx.coroutines.android)
}
