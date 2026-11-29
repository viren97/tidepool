plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-Xjsr305=strict")
    }
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    // tide.yaml parsing (MVP.md §9). Versions come from the Spring Boot BOM (Jackson 3).
    implementation(libs.jackson.dataformat.yaml)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.kotlin.reflect)
    // tide.yaml validation (MVP.md §5, §11). Bean Validation 3.x; version from the Spring Boot BOM.
    implementation(libs.hibernate.validator)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
