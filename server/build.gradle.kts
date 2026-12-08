plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-Xjsr305=strict")
        // Parameter names in bytecode, for Spring Data query parameters.
        javaParameters = true
    }
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(project(":core"))
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.actuator)
    // UI (MVP.md §9): Thymeleaf + htmx (one JS file, served as a webjar), "Sign in with Slack".
    implementation(libs.spring.boot.starter.thymeleaf)
    implementation(libs.spring.boot.starter.security)
    implementation(libs.spring.boot.starter.oauth2.client)
    implementation(libs.webjars.locator)
    runtimeOnly(libs.htmx)
    implementation(libs.kotlin.reflect)
    implementation(libs.jackson.module.kotlin)
    // Tidepool's own state (MVP.md §9): Postgres (RDS) + Flyway.
    implementation(libs.spring.boot.starter.data.jdbc)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.flyway.postgresql)
    runtimeOnly(libs.postgresql)
    // Deployer (MVP.md §9): typed manifests, server-side apply, watches, logs.
    implementation(platform(libs.fabric8.bom))
    implementation(libs.fabric8.client)
    // AWS (MVP.md §9): ECR for image tags and digests.
    implementation(platform(libs.aws.bom))
    implementation(libs.aws.ecr)
    // GitHub (MVP.md §9): App auth, Actions runs, jobs and dispatch.
    implementation(libs.hub4j.github.api)

    implementation(libs.slack.bolt.socket.mode)
    implementation(libs.java.websocket)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.spring.security.test)
    testImplementation(libs.fabric8.server.mock)
    // k3s for `integration` tests (versions from the Spring Boot BOM).
    testImplementation(libs.testcontainers.k3s)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.spring.boot.testcontainers)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// Tests here reuse core's sample tide.yaml fixtures (fixtures/tide/*.yaml).
sourceSets {
    test {
        resources.srcDir(project(":core").file("src/test/resources"))
    }
}

// The `tidepool-server` image (MVP.md §9), built with Cloud Native Buildpacks, no Dockerfile:
// ./gradlew :server:bootBuildImage -PimageName=<acct>.dkr.ecr.<region>.amazonaws.com/tidepool-server:<tag>
tasks.bootBuildImage {
    imageName.set(providers.gradleProperty("imageName").orElse("tidepool-server:${project.version}"))
}

