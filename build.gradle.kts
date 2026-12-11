plugins {
    java
    alias(libs.plugins.spring.boot) apply false
    alias(libs.plugins.avro) apply false
    alias(libs.plugins.protobuf) apply false
}

allprojects {
    group = "com.ecommerce"
    version = "0.0.1-SNAPSHOT"

    repositories {
        mavenCentral()

        // Добавление репозитория Confluent для Avro сериализации и Schema Registry клиентов
        maven {
            url = uri("https://packages.confluent.io/maven/")
        }
    }
}

// Получение каталога версий и ссылку на BOM
val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
val springBootBom = catalog.findLibrary("spring-boot-dependencies").get()
val testcontainersBom = catalog.findLibrary("testcontainers-bom").get()

subprojects {
    apply(plugin = "java")
    apply(plugin = "checkstyle")
    apply(plugin = "jacoco")

    // Настройка версии Java в проекте
    configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(21))
        }
    }

    // Настройка checkstyle
    configure<CheckstyleExtension> {
        toolVersion = "10.18.1"
        isIgnoreFailures = false
        maxWarnings = 0
        configFile = rootProject.file("config/checkstyle/checkstyle.xml")
    }

    // Настройка версии JaCoCo
    configure<JacocoPluginExtension> {
        toolVersion = "0.8.12"
    }

    dependencies {

        val bom = platform(springBootBom)

        // Подключение BOM
        implementation(bom)

        annotationProcessor(bom)
        annotationProcessor("org.projectlombok:lombok")

        compileOnly("org.projectlombok:lombok")

        testAnnotationProcessor(bom)
        testAnnotationProcessor("org.projectlombok:lombok")
        testCompileOnly("org.projectlombok:lombok")
        testImplementation("org.springframework.boot:spring-boot-starter-test")
    }

    // Запуск unit тестов
    tasks.withType<Test> {
        useJUnitPlatform()
        environment("DOCKER_API_VERSION", "1.44")
        finalizedBy(tasks.withType<JacocoReport>())
    }

    val jacocoExclusions = listOf(
        "**/dto/**",
        "**/domain/**",
        "**/model/**",
        "**/entity/**",
        "**/config/**",
        "**/*Application*",
        "**/com/ecommerce/common/**"
    )

    fun excludeJacocoDirectories(classDirectories: ConfigurableFileCollection) {
        classDirectories.setFrom(
            files(classDirectories.files.map { dir ->
                project.fileTree(dir) {
                    exclude(jacocoExclusions)
                }
            })
        )
    }

    tasks.withType<JacocoReport> {
        dependsOn(tasks.withType<Test>())
        reports {
            xml.required.set(true)
            html.required.set(true)
        }
        afterEvaluate {
            excludeJacocoDirectories(classDirectories)
        }
    }

    if (project.name != "common-lib") {
        dependencies {
            implementation(catalog.findLibrary("logstash-logback-encoder").get())
            implementation(catalog.findLibrary("micrometer-registry-prometheus").get())
            implementation(catalog.findLibrary("micrometer-tracing-bridge-otel").get())
            implementation(catalog.findLibrary("opentelemetry-exporter-otlp").get())
            implementation(catalog.findLibrary("micrometer-context-propagation").get())

            testImplementation(platform(testcontainersBom))
            testImplementation(catalog.findLibrary("spring-boot-starter-webflux").get())
            testImplementation(catalog.findLibrary("spring-boot-testcontainers").get())
            testImplementation(catalog.findLibrary("testcontainers-junit-jupiter").get())
        }

        tasks.withType<JacocoCoverageVerification> {
            dependsOn(tasks.withType<Test>())
            afterEvaluate {
                excludeJacocoDirectories(classDirectories)
            }
            violationRules {
                rule {
                    limit {
                        counter = "INSTRUCTION"
                        value = "COVEREDRATIO"
                        minimum = "0.80".toBigDecimal()
                    }
                }
            }
        }

        tasks.named("check") {
            dependsOn(tasks.withType<JacocoCoverageVerification>())
        }
    }

    tasks.withType<Checkstyle> {
        exclude("**/build/**")
        exclude("**/generated/**")
    }
}