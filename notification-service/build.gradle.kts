plugins {
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(project(":common-lib"))
    implementation(libs.spring.boot.starter.web)
    implementation(libs.spring.boot.starter.validation)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.springdoc.openapi.starter.webmvc.ui)

    // Email (SMTP / Mailpit)
    implementation(libs.spring.boot.starter.mail)

    // MongoDB
    implementation(libs.spring.boot.starter.data.mongodb)

    // Redis
    implementation(libs.spring.boot.starter.data.redis)

    // Testcontainers
    testImplementation(libs.spring.boot.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.mongodb)
    testImplementation(libs.testcontainers.redpanda)
    testImplementation(libs.spring.kafka.test)
}