import java.net.URI
import java.net.InetAddress
import java.util.Base64

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  id("com.chaquo.python")
  id("com.google.protobuf") version "0.10.1"
}

fun String?.usableOrigin(): String? {
  val raw = this?.trim().orEmpty()
  if (raw.isBlank() || raw.contains("CONFIGURATION_REQUIRED", true) ||
    raw.contains("placeholder", true) || raw.any { it.isWhitespace() }) return null
  val uri = runCatching { URI(raw) }.getOrNull() ?: return null
  val host = uri.host?.lowercase().orEmpty()
  if (!uri.scheme.equals("https", true) || host.isBlank() || uri.userInfo != null ||
    uri.query != null || uri.fragment != null || uri.path.orEmpty().trimEnd('/').isNotBlank() ||
    uri.port == 0 || uri.port !in -1..65535) return null
  return if (uri.port == -1) "https://$host" else "https://$host:${uri.port}"
}
val endpointLockRaw = providers.gradleProperty("destinedfxEndpointsLocked").orNull?.trim()
  ?: System.getenv("DESTINEDFX_ENDPOINTS_LOCKED")?.trim().orEmpty()
val codespacesHostDiscoveryRaw = providers.gradleProperty("destinedfxCodespacesHostDiscovery").orNull?.trim()
  ?: System.getenv("DESTINEDFX_CODESPACES_HOST_DISCOVERY")?.trim().orEmpty()
val destinedFxCodespacesHostDiscovery = when (codespacesHostDiscoveryRaw.lowercase()) {
  "", "false" -> false
  "true" -> true
  else -> error("destinedfxCodespacesHostDiscovery must be true or false.")
}
val destinedFxEndpointsLocked = when (endpointLockRaw.lowercase()) {
  "", "false" -> false
  "true" -> true
  else -> error("destinedfxEndpointsLocked must be true or false.")
}
require(!destinedFxCodespacesHostDiscovery || destinedFxEndpointsLocked) {
  "Codespaces host discovery is only permitted in an endpoint-locked APK."
}
val mt5ManagedServiceUrlFromGradle = providers.gradleProperty("mt5ManagedServiceUrl").orNull.orEmpty().trim()
val managementApiOriginFromGradle = providers.gradleProperty("managementApiOrigin").orNull.orEmpty().trim()
// Exact locked Codespaces bootstrap case only: both flags true and both origins
// explicitly supplied as the placeholder via Gradle properties. Every other
// build (including real/release locked builds) keeps full origin validation.
val codespacesBootstrapBuild = destinedFxEndpointsLocked && destinedFxCodespacesHostDiscovery &&
  mt5ManagedServiceUrlFromGradle == "__CONFIGURATION_REQUIRED__" &&
  managementApiOriginFromGradle == "__CONFIGURATION_REQUIRED__"
val mt5ManagedServiceUrlFromEnv = System.getenv("MT5_MANAGED_SERVICE_URL").orEmpty().trim()
val mt5ManagedServiceUrlFromFile = rootProject.file(".env").takeIf { it.isFile }
  ?.readLines()
  ?.firstOrNull { it.trim().startsWith("MT5_MANAGED_SERVICE_URL=") }
  ?.substringAfter("=")
  ?.trim()
  ?.removeSurrounding("\"")
  ?.removeSurrounding("'")
  .orEmpty()
val mt5ManagedServiceUrl = if (codespacesBootstrapBuild) "__CONFIGURATION_REQUIRED__" else
  mt5ManagedServiceUrlFromGradle.usableOrigin()
    ?: mt5ManagedServiceUrlFromEnv.usableOrigin()
    ?: mt5ManagedServiceUrlFromFile.usableOrigin()
    ?: "https://destinedfx-managed-bridge.onrender.com"
val mt5ManagedServiceUrlBuildValue = mt5ManagedServiceUrl.ifBlank { "__CONFIGURATION_REQUIRED__" }
  .replace("\\", "\\\\")
  .replace("\"", "\\\"")
val managementApiOrigin = if (codespacesBootstrapBuild) "__CONFIGURATION_REQUIRED__" else
  managementApiOriginFromGradle.usableOrigin()
    ?: System.getenv("MANAGEMENT_API_ORIGIN").usableOrigin()
    ?: rootProject.file(".env").takeIf { it.isFile }?.readLines()
      ?.firstOrNull { it.trim().startsWith("MANAGEMENT_API_ORIGIN=") }
      ?.substringAfter("=")?.trim()?.removeSurrounding("\"")?.removeSurrounding("'")
      .usableOrigin()
    ?: "https://destinedfx-managed-bridge.onrender.com"
require(codespacesBootstrapBuild ||
  (managementApiOrigin.isNotBlank() && !managementApiOrigin.contains("CONFIGURATION_REQUIRED", true))) {
  "MANAGEMENT_API_ORIGIN must be configured; empty/placeholder origin fails the build."
}
val managementApiOriginBuildValue = managementApiOrigin.replace("\\", "\\\\").replace("\"", "\\\"")
val destinedFxDebugKeystorePath = System.getenv("DESTINEDFX_DEBUG_KEYSTORE_PATH")?.trim().orEmpty()

if (destinedFxEndpointsLocked && !codespacesBootstrapBuild) {
  fun requirePublicHttpsOrigin(raw: String, name: String) {
    val uri = runCatching { URI(raw) }.getOrNull()
      ?: error("$name must be a valid HTTPS origin.")
    val host = uri.host?.lowercase().orEmpty()
    require(uri.scheme.equals("https", true) && host.isNotBlank() && uri.userInfo == null &&
      uri.query == null && uri.fragment == null && uri.path.orEmpty().trimEnd('/').isBlank() &&
      uri.port != 0 && uri.port in -1..65535) {
      "$name must be a bare HTTPS origin without credentials, path, query or fragment."
    }
    val reservedHostSuffixes = listOf(
      ".example", ".example.com", ".example.net", ".localhost",
      ".test", ".invalid", ".local", ".internal", ".onion"
    )
    require(host !in setOf("localhost", "example.com", "example.net", "127.0.0.1", "0.0.0.0", "::1") && !host.contains("example") &&
      reservedHostSuffixes.none { host.endsWith(it) } && !host.contains("placeholder") &&
      !host.matches(Regex("^[0-9.]+$")) && !host.contains(":")) {
      "$name cannot use a placeholder, private literal or localhost address."
    }
  }
  requirePublicHttpsOrigin(mt5ManagedServiceUrl, "MT5_MANAGED_SERVICE_URL")
  requirePublicHttpsOrigin(managementApiOrigin, "MANAGEMENT_API_ORIGIN")
  require(URI(mt5ManagedServiceUrl).host.lowercase() != URI(managementApiOrigin).host.lowercase()) {
    "Bridge and management API must use the two distinct hostnames configured by the self-hosted host."
  }
}
val codespacesGithubClientIdRaw = providers.gradleProperty("codespacesGithubClientId").orNull?.trim()
  ?: System.getenv("CODESPACES_GITHUB_CLIENT_ID")?.trim()
  ?: rootProject.file(".env").takeIf { it.isFile }?.readLines()
    ?.firstOrNull { it.trim().startsWith("CODESPACES_GITHUB_CLIENT_ID=") }
    ?.substringAfter("=")?.trim()?.removeSurrounding("\"")?.removeSurrounding("'")
    .orEmpty()
val codespacesGithubClientId = codespacesGithubClientIdRaw
  .takeUnless { it.isBlank() || it == "__CONFIGURATION_REQUIRED__" }
  .orEmpty()
require(codespacesGithubClientId.isBlank() || codespacesGithubClientId.matches(Regex("[A-Za-z0-9._-]{8,128}"))) {
  "CODESPACES_GITHUB_CLIENT_ID must be the public Client ID of your GitHub OAuth App."
}
val codespacesGithubClientIdBuildValue = codespacesGithubClientId.replace("\\", "\\\\").replace("\"", "\\\"")
val emulatorAcceptedRaw = providers.gradleProperty("destinedfxEmulatorAccepted").orNull?.trim()
  ?: System.getenv("DESTINEDFX_EMULATOR_ACCEPTED")?.trim().orEmpty()
val destinedFxEmulatorAccepted = when (emulatorAcceptedRaw.lowercase()) {
  "", "false" -> false
  "true" -> true
  else -> error("destinedfxEmulatorAccepted must be true or false.")
}

// DestinedFX Bot robot icon: exact owner artwork stored as text (base64) in
// icon-assets/ and decoded into generated resources at build time, so the
// launcher/adaptive/splash/in-app icon is the robot with no golden emblem.
// AGP 9 note: res.srcDir(...) is a deprecation ERROR and the generated
// `java` accessor shadows the java.* package in this script, so this task
// uses an imported Base64 and the source set below uses directories.add.
// directories is a plain Set<String> with no builtBy, therefore every
// resource/Kotlin task explicitly dependsOn this decode (see after
// android{}); preBuild alone does not order merge/process resources.
val decodeRobotIcon by tasks.registering {
  val inputDir = layout.projectDirectory.dir("icon-assets")
  val outputDir = layout.buildDirectory.dir("generated/robotIconRes")
  inputs.dir(inputDir)
  outputs.dir(outputDir)
  doLast {
    val expected = listOf(
      "drawable__destinedfx_robot_icon.jpg.b64",
      "mipmap-hdpi__ic_launcher.png.b64",
      "mipmap-hdpi__ic_launcher_round.png.b64",
      "mipmap-mdpi__ic_launcher.png.b64",
      "mipmap-mdpi__ic_launcher_round.png.b64",
      "mipmap-xhdpi__ic_launcher.png.b64",
      "mipmap-xhdpi__ic_launcher_round.png.b64",
      "mipmap-xxhdpi__ic_launcher.png.b64",
      "mipmap-xxhdpi__ic_launcher_round.png.b64",
      "mipmap-xxxhdpi__ic_launcher.png.b64",
      "mipmap-xxxhdpi__ic_launcher_round.png.b64",
    )
    val files = inputDir.asFile.listFiles { f -> f.name.endsWith(".b64") }
      ?.sortedBy { it.name }.orEmpty()
    check(files.map { it.name } == expected) {
      "Robot icon assets missing or unexpected in icon-assets/: " +
        "expected $expected, found ${files.map { it.name }}"
    }
    val outRoot = outputDir.get().asFile
    outRoot.deleteRecursively()
    files.forEach { file ->
      val targetName = file.name.removeSuffix(".b64")
      val (resDir, fileName) = targetName.split("__", limit = 2)
      val target = outRoot.resolve(resDir).resolve(fileName)
      target.parentFile.mkdirs()
      val bytes = Base64.getMimeDecoder().decode(file.readText())
      check(bytes.isNotEmpty()) { "Robot icon asset decoded empty: ${file.name}" }
      target.writeBytes(bytes)
    }
  }
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.destinedfx.qwvzxp"
    minSdk = 24
    targetSdk = 36
    versionCode = 93
    versionName = "1.0.93"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    buildConfigField("String", "MT5_MANAGED_SERVICE_URL", "\"$mt5ManagedServiceUrlBuildValue\"")
    buildConfigField("String", "MANAGEMENT_API_ORIGIN", "\"$managementApiOriginBuildValue\"")
    buildConfigField("String", "CODESPACES_GITHUB_CLIENT_ID", "\"$codespacesGithubClientIdBuildValue\"")
    buildConfigField("boolean", "DESTINEDFX_ENDPOINTS_LOCKED", destinedFxEndpointsLocked.toString())
    buildConfigField("boolean", "DESTINEDFX_CODESPACES_HOST_DISCOVERY", destinedFxCodespacesHostDiscovery.toString())
    buildConfigField("boolean", "DESTINEDFX_EMULATOR_ACCEPTED", destinedFxEmulatorAccepted.toString())
    ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
  }

  val releaseKeystorePath = System.getenv("KEYSTORE_PATH")?.trim().orEmpty()
  val releaseStorePassword = System.getenv("STORE_PASSWORD")?.trim().orEmpty()
  val releaseKeyPassword = System.getenv("KEY_PASSWORD")?.trim().orEmpty()
  val releaseSigningReady = releaseKeystorePath.isNotBlank() && file(releaseKeystorePath).isFile &&
    releaseStorePassword.isNotBlank() && releaseKeyPassword.isNotBlank()
  val allowUnsignedRelease = System.getenv("DESTINEDFX_ALLOW_UNSIGNED_RELEASE") == "1"

  signingConfigs {
    create("release") {
      val keystorePath = releaseKeystorePath.ifBlank { "${rootDir}/upload-keystore.jks" }
      storeFile = file(keystorePath)
      storePassword = releaseStorePassword.takeIf { it.isNotBlank() }
      keyAlias = "destinedfx-upload"
      keyPassword = releaseKeyPassword.takeIf { it.isNotBlank() }
    }
    if (destinedFxDebugKeystorePath.isNotBlank()) {
      create("destinedfxCiDebug") {
        storeFile = file(destinedFxDebugKeystorePath)
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
      }
    }
  }

  buildTypes {
    release {
      buildConfigField("String", "APK_BUILD_LABEL", "\"RELEASE APK - DEMO DEFAULT - REAL MT5 AVAILABLE AFTER CONFIRMATION\"")
      buildConfigField("String", "MT5_MANAGED_SERVICE_URL", "\"$mt5ManagedServiceUrlBuildValue\"")
      buildConfigField("String", "MANAGEMENT_API_ORIGIN", "\"$managementApiOriginBuildValue\"")
      buildConfigField("String", "CODESPACES_GITHUB_CLIENT_ID", "\"$codespacesGithubClientIdBuildValue\"")
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      if (releaseSigningReady) {
        signingConfig = signingConfigs.getByName("release")
      }
    }
    debug {
      buildConfigField("String", "APK_BUILD_LABEL", "\"DEBUG APK - DEMO DEFAULT - REAL MT5 AVAILABLE AFTER CONFIRMATION\"")
      if (destinedFxDebugKeystorePath.isNotBlank()) {
        signingConfig = signingConfigs.getByName("destinedfxCiDebug")
      }
      buildConfigField("String", "MT5_MANAGED_SERVICE_URL", "\"$mt5ManagedServiceUrlBuildValue\"")
      buildConfigField("String", "MANAGEMENT_API_ORIGIN", "\"$managementApiOriginBuildValue\"")
      buildConfigField("String", "CODESPACES_GITHUB_CLIENT_ID", "\"$codespacesGithubClientIdBuildValue\"")
      // Explicit in debug (bootstrap APK is debug) so the generated
      // BuildConfig carries the locked/discovery flags beside the origins
      // above, exactly as defaultConfig declares them. Values unchanged.
      buildConfigField("boolean", "DESTINEDFX_ENDPOINTS_LOCKED", destinedFxEndpointsLocked.toString())
      buildConfigField("boolean", "DESTINEDFX_CODESPACES_HOST_DISCOVERY", destinedFxCodespacesHostDiscovery.toString())
    }
  }

  gradle.taskGraph.whenReady {
    if (allTasks.any { it.name.contains("Release", ignoreCase = true) } && !allowUnsignedRelease) {
      // Production release signing is gated by the owner's upload key. The
      // tagged release workflow may explicitly allow an unsigned release APK.
      require(releaseSigningReady) {
        "Production release signing requires the owner's upload keystore and passwords."
      }
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      all { testTask ->
        // Bound the unit-test worker on hosted runners. Without this, Dispatchers.Default
        // observes the host's very high CPU count and can spawn dozens of worker threads.
        testTask.maxHeapSize = "1536m"
        testTask.maxParallelForks = 1
        // Robolectric can leave Compose roots/animations registered after an ActivityScenario
        // test. Isolate each class so one class cannot keep later Compose tests non-idle.
        testTask.forkEvery = 1
        testTask.jvmArgs("-XX:ActiveProcessorCount=2")
        // The CI job seeds this directory with the exact instrumented Android SDK jar
        // so Robolectric does not perform one independent Maven download per test class.
        val robolectricDependencyDir = System.getenv("ROBOLECTRIC_DEPENDENCY_DIR").orEmpty()
        if (robolectricDependencyDir.isNotBlank()) {
          testTask.systemProperty("robolectric.dependency.dir", robolectricDependencyDir)
        }
        val robolectricRepository = System.getenv("ROBOLECTRIC_DEPENDENCY_REPO_URL")
          ?.trim()
          ?.takeIf { it.startsWith("https://") }
          ?: "https://repo.maven.apache.org/maven2"
        testTask.systemProperty("robolectric.dependency.repo.url", robolectricRepository)
        testTask.systemProperty("robolectric.dependency.repo.id", "maven-central")
      }
    }
  }
  // The auto-bot acceptance suite is pure Kotlin + JUnit, so one copy runs on the JVM (fast check)
  // and on the API 34 emulator (connectedDebugAndroidTest) with identical assertions.
  sourceSets {
    getByName("main").res.directories.add(
      layout.buildDirectory.dir("generated/robotIconRes").get().asFile.absolutePath
    )
    getByName("test").java.directories.add("src/sharedTest/java")
    getByName("androidTest").java.directories.add("src/sharedTest/java")
  }
  lint {
    abortOnError = false
    checkReleaseBuilds = false
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// Robot icon decode must run before anything that reads main resources:
// merge/process/package/generate *Resources (AAPT link), Kotlin/KSP
// compilation (R.drawable.destinedfx_robot_icon) and lint. Without this,
// a clean build can merge an empty generated/robotIconRes and fail with
// unresolved @mipmap/ic_launcher / @drawable/destinedfx_robot_icon, or
// silently package without the robot icon. Fail-loud decode is retained.
tasks.configureEach {
  if (name == "preBuild" ||
    name.matches(Regex("(merge|process|package|generate).*Resources|compile.*Kotlin|ksp.*|lint.*"))
  ) {
    dependsOn(decodeRobotIcon)
  }
}

chaquopy {
  defaultConfig {
    version = "3.12"
    buildPython("/usr/bin/python3.12")
    pip { install("tzdata==2025.2") }
  }
  sourceSets {
    getByName("main") {
      setSrcDirs(listOf("../bridge"))
      include("quantitative.py")
    }
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  // Explicit buildConfigField origins above are authoritative. Without this,
  // the plugin re-injects MANAGEMENT_API_ORIGIN from .env/.env.example (real
  // Render host) over the locked-bootstrap placeholder, while
  // MT5_MANAGED_SERVICE_URL (absent from .env.example) keeps its placeholder.
  ignoreList.add("MANAGEMENT_API_ORIGIN")
  ignoreList.add("MT5_MANAGED_SERVICE_URL")
  ignoreList.add("CODESPACES_GITHUB_CLIENT_ID")
}

// Dependencies
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  // Preview-only code (and its Latin Lorem ipsum sample text) must not ship
  // in the release APK; it lives with the debug screenshot activity instead.
  debugImplementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.lifecycle.process)
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.security.crypto)
  // SQLCipher encrypts all Room user/trade/execution records at rest; 4.17.0 supports Room 2 and Android API 23+.
  implementation("net.zetetic:sqlcipher-android:4.17.0@aar")
  implementation("androidx.sqlite:sqlite:2.6.2")
  implementation(libs.androidx.biometric)
  implementation(libs.coil.compose)
  implementation(libs.play.services.auth)
  implementation("androidx.browser:browser:1.8.0")
  implementation(libs.converter.moshi)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.logging.interceptor)
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  implementation("com.google.protobuf:protobuf-kotlin-lite:4.28.3")
  implementation(libs.retrofit)
  // Bundled, offline on-device OCR for chart labels; no screenshots are sent to a service.
  implementation("com.google.mlkit:text-recognition:16.0.1")
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation("org.json:json:20231013")
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  // Pin the Robolectric native runtime module that was intermittently rate-limited by Maven Central.
  testImplementation("org.robolectric:nativeruntime-dist-compat:1.0.18")
  testImplementation("com.squareup.okhttp3:mockwebserver:4.10.0")
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
  "ksp"(libs.moshi.kotlin.codegen)
}

protobuf {
  protoc { artifact = "com.google.protobuf:protoc:4.28.3" }
  generateProtoTasks {
    all().configureEach {
      builtins {
        create("java") { option("lite") }
      }
    }
  }
}
