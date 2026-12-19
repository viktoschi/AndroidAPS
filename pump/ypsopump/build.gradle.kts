plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.metro)
    id("android-module-dependencies")
    id("test-module-dependencies")
    id("jacoco-module-dependencies")
}

android {
    namespace = "app.aaps.pump.ypsopump"

    // The bench probe (issue 11) is test code only: its JVM tests and its on-phone entry point share it.
    sourceSets {
        getByName("test").kotlin.directories.add("src/benchProbe/kotlin")
        getByName("androidTest").kotlin.directories.add("src/benchProbe/kotlin")
    }
}

ksp {
    arg("room.incremental", "true")
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    api(project(":pump:ypsopump:protocol"))
    implementation(project(":core:data"))
    implementation(project(":core:interfaces"))
    implementation(project(":core:keys"))
    implementation(project(":core:ui"))
    implementation(project(":core:utils"))
    // The in-tree emulator, picked by the `emulate_ypsopump` option (YpsoBindings).
    implementation(project(":pump:ypsopump:emulator"))

    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)

    testImplementation(project(":shared:tests"))
    testImplementation(project(":pump:ypsopump:emulator"))
    // The shared Bluetooth transport contract runs on Robolectric, a JUnit 4 runner.
    testImplementation(libs.org.robolectric)
    testRuntimeOnly(libs.org.junit.vintage.engine)
}
