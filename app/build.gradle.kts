import com.android.build.api.artifact.SingleArtifact
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    // El JSON de la API de la caja principal (entrega 2).
    alias(libs.plugins.kotlin.serialization)
    // Baseline Profile y Startup Profile (docs: generarlos con :baselineprofile; medir con :benchmark).
    alias(libs.plugins.androidx.baselineprofile)
}

// La versión de la app (docs/plan.md, «Versiones»): MAYOR.MENOR.PARCHE; el código de versión se deriva de ella.
val versionApp = "0.5.12"
val (mayor, menor, parche) = versionApp.split(".").map { it.toInt() }

// La llave de los APK de prueba (docs/plan.md, «Versiones»): en GitHub Actions llega por variables de entorno (de los
// secretos FIRMA_*); en la PC, de ~/.config/papeleria-pos-android/firma.properties. Sin ella el release sale sin firmar.
// La llave y su clave nunca van al repositorio.
val firma: Map<String, String>? = run {
    val almacen = providers.environmentVariable("FIRMA_ALMACEN").orNull
    if (almacen != null) {
        mapOf(
            "almacen" to almacen,
            "clave" to providers.environmentVariable("FIRMA_CLAVE").get(),
            "alias" to providers.environmentVariable("FIRMA_ALIAS").get(),
        )
    } else {
        val archivo = File(System.getProperty("user.home"), ".config/papeleria-pos-android/firma.properties")
        if (!archivo.isFile) null else Properties().apply { archivo.inputStream().use(::load) }
            .let { p -> listOf("almacen", "clave", "alias").associateWith { p.getProperty(it) ?: error("Falta «$it» en $archivo") } }
    }
}

// -PconX86: agrega x86_64 a benchmarkRelease (el release solo trae ARM; el emulador x86_64 corre ARM traducido, más lento).
val conX86 = providers.gradleProperty("conX86").isPresent

android {
    namespace = "mx.papeleriapos.android"
    compileSdk { version = release(37) }
    defaultConfig {
        applicationId = "mx.papeleriapos.android"
        minSdk = 24
        targetSdk = 36
        versionCode = mayor * 10_000 + menor * 100 + parche
        versionName = versionApp
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // El commit con que se armó, para la sesión de prueba (docs/pruebas-en-tienda.md).
        buildConfigField("String", "COMMIT", "\"${commitActual()}\"")
    }
    signingConfigs {
        if (firma != null) {
            create("prueba") {
                storeFile = file(firma.getValue("almacen"))
                storePassword = firma.getValue("clave")
                keyAlias = firma.getValue("alias")
                keyPassword = firma.getValue("clave")
            }
        }
    }
    buildTypes {
        release {
            optimization { enable = true }
            if (firma != null) signingConfig = signingConfigs.getByName("prueba")
            // Las reglas de Android más las que les faltan a las bibliotecas con R8 en modo completo (ML Kit).
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        }
        // Los dos tipos que usa el plugin androidx.baselineprofile, declarados aquí por AGP 9: si el plugin los copia del
        // release (initWith), nonMinifiedRelease hereda optimization { enable = true } y sale ofuscado, y el perfil
        // tendría nombres que no existen en el APK final. Declarados aquí, el plugin solo los hace no depurables,
        // perfilables y firmados con la llave de depuración.
        create("nonMinifiedRelease") {
            // Sin R8: el perfil se genera con los nombres reales; R8 los reescribe al armar el release. Todas las ABI.
            optimization { enable = false }
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
        create("benchmarkRelease") {
            // Lo mismo que el release (R8, perfil incluido), instalable para Macrobenchmark.
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            if (conX86) ndk { abiFilters += "x86_64" }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        // Robolectric necesita los recursos para las pruebas de Compose.
        unitTests.isIncludeAndroidResources = true
    }
}

baselineProfile {
    // Un solo perfil en src/main/generated/baselineProfiles (baseline-prof.txt y startup-prof.txt): lo usan release y
    // benchmarkRelease. Se genera a mano con :app:generateBaselineProfile y va en git.
    mergeIntoMain = true
    saveInSrc = true
    automaticGenerationDuringBuild = false
}

// Solo la red de la tienda (docs/plan.md, «Decisiones», «Red y privacidad»): el manifiesto final de cada variante pide solo
// cámara, vibración, Internet (para hablar con la caja principal; la app solo acepta direcciones privadas, y a GitHub solo
// sale cuando el dueño toca «Buscar versión nueva»), la huella (un permiso normal, para entrar) e instalar paquetes (para
// entregarle a Android la actualización bajada), y no trae el envío de estadísticas de ML Kit (datatransport). Una
// biblioteca nueva puede meter otros permisos al combinar los manifiestos; esta revisión corre antes de armar cada APK y
// lo detiene.
abstract class VerificarPermisos : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val manifiesto: RegularFileProperty

    @get:OutputFile
    abstract val marca: RegularFileProperty

    @TaskAction
    fun verificar() {
        val texto = manifiesto.get().asFile.readText()
        val permisos = Regex("""<uses-permission[^>]*android:name="([^"]+)"""").findAll(texto).map { it.groupValues[1] }.toSet()
        // El de AndroidX es de firma: solo protege los receptores de la propia app, no da acceso a nada.
        val sobran = permisos.filterNot {
            it == "android.permission.CAMERA" || it == "android.permission.VIBRATE" || it == "android.permission.INTERNET" ||
                it == "android.permission.USE_BIOMETRIC" || it == "android.permission.REQUEST_INSTALL_PACKAGES" ||
                it.endsWith(".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
        check(sobran.isEmpty()) {
            "El manifiesto pide permisos de más (la app solo usa cámara, vibración, Internet, la huella e instalar su actualización): $sobran"
        }
        check("ACCESS_NETWORK_STATE" !in texto) { "El manifiesto pide el estado de la red: la app no lo usa" }
        check("datatransport" !in texto) { "El manifiesto trae el envío de estadísticas de ML Kit (datatransport)" }
        marca.get().asFile.writeText("ok\n")
    }
}

androidComponents {
    onVariants { variante ->
        val nombre = variante.name.replaceFirstChar { it.uppercase() }
        val revision = tasks.register<VerificarPermisos>("verificarPermisos$nombre") {
            manifiesto.set(variante.artifacts.get(SingleArtifact.MERGED_MANIFEST))
            marca.set(layout.buildDirectory.file("intermediates/permisos/${variante.name}.txt"))
        }
        tasks.matching { it.name == "assemble$nombre" }.configureEach { dependsOn(revision) }
    }
}

fun commitActual(): String =
    providers.exec {
        commandLine("git", "rev-parse", "--short", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().ifEmpty { "desconocido" }

dependencies {
    constraints {
        // CameraX pide 1.1.0 y androidx.test 1.2.0: con la resolución consistente, las pruebas no compilan si no se sube.
        implementation("androidx.concurrent:concurrent-futures-ktx:1.2.0")
    }
    implementation(project(":escaner"))
    // La lógica del POS en el celular: su búsqueda y su cálculo del precio, portados (docs/propuesta-interfaz.md, «Lo que cambia por dentro»).
    implementation(project(":pos"))
    // Para la configuración de CameraX desde la Application y calentar el proveedor.
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
    // La conexión con la caja principal (entrega 2): HTTP y el JSON de su API.
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    // Instala el Baseline Profile al instalar desde fuera de Play (1.4.1: el mínimo para el plugin 1.5).
    implementation(libs.androidx.profileinstaller)
    baselineProfile(project(":baselineprofile"))
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.okhttp.mockwebserver)
    // La caja principal de mentira con TLS de verdad (su certificado con la llave del servicio): solo en las pruebas.
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.uiautomator)
}
