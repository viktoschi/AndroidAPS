plugins {
    alias(libs.plugins.android.library)
    id("android-module-dependencies")
    id("test-module-dependencies")
    id("jacoco-module-dependencies")
}

android {
    namespace = "app.aaps.pump.ypsopump.emulator"
}

dependencies {
    api(project(":pump:ypsopump:protocol"))

    testImplementation(project(":shared:tests"))
}
