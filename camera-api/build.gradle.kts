import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Contrato das câmeras externas (controle + live view), sem marca e sem Android: drivers,
// core-media e telas dependem só daqui (ver .docs/AUDITORIA_BDSM.md, seção 4).
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// O plugin Kotlin/JVM põe o compilador de scripts (.kts) no classpath de plugins do compilador; este
// módulo não tem scripts, e os módulos Android do projeto também não o usam.
configurations.matching { it.name.startsWith("kotlinCompilerPluginClasspath") }.configureEach {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-scripting-compiler-embeddable")
}

dependencies {
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// O CI roda `testDebugUnitTest` (tarefa dos módulos Android): o mesmo nome aqui roda os testes JVM.
tasks.register("testDebugUnitTest") {
    group = "verification"
    description = "Roda os testes JVM do camera-api (alias do nome usado pelos módulos Android)."
    dependsOn(tasks.named("test"))
}
