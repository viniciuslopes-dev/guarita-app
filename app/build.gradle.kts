import java.util.Properties
plugins { id("com.android.application"); kotlin("android"); kotlin("plugin.compose") }
val signing = Properties().apply { rootProject.file("assinatura.properties").takeIf { it.exists() }?.inputStream()?.use(::load) }
android {
    namespace = "guarita.app"
    compileSdk = 36
    defaultConfig { applicationId = "br.pessoal.guarita"; minSdk = 26; targetSdk = 36; versionCode = 3; versionName = "0.3"; ndk { abiFilters += "arm64-v8a" } }
    // Sem assinatura.properties, o release sai sem assinatura; para experimentar, use o debug.
    signingConfigs { if (signing.isNotEmpty()) create("pessoal") {
        storeFile = rootProject.file(signing.getProperty("arquivo")); storePassword = signing.getProperty("senha"); keyAlias = "guarita"; keyPassword = signing.getProperty("senha")
    } }
    buildTypes { release { isMinifyEnabled = true; isShrinkResources = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "regras.pro"); signingConfig = signingConfigs.findByName("pessoal") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2025.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    implementation("org.opencv:opencv:4.12.0") // reconhece o angulo da camera
    implementation("com.google.android.gms:play-services-auth:22.0.0") // autoriza o Google Drive
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
}
