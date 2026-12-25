plugins {
    kotlin("multiplatform") version "2.0.21"
    kotlin("plugin.serialization") version "2.0.21"
    `maven-publish`
}

group = "io.restfs"
val enableIos = System.getProperty("os.name").startsWith("Mac") ||
    providers.gradleProperty("enableIos").orNull.toBoolean()

kotlin {
    jvm {
        compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    }
    if (enableIos) {
        iosArm64()
        iosX64()
        iosSimulatorArm64()
    }
    sourceSets {
        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
            api("io.ktor:ktor-client-core:3.0.3")
        }
        jvmMain.dependencies {
            implementation("io.ktor:ktor-client-okhttp:3.0.3")
        }
        jvmTest.dependencies {
            implementation("io.ktor:ktor-client-mock:3.0.3")
        }
        if (enableIos) iosMain.dependencies {
            implementation("io.ktor:ktor-client-darwin:3.0.3")
            implementation("com.squareup.okio:okio:3.9.1")
            implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")
        }

    }
}

tasks.withType<Jar>().configureEach { from("LICENSE") { into("META-INF") } }
publishing {
    repositories { maven { name = "stage"; url = uri("../target/stage/${project.version}/maven") } }
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("RestFS Kotlin SDK")
            description.set("Multiplatform client for the RestFS v1 API")
            licenses { license { name.set("Apache License, Version 2.0"); url.set("https://www.apache.org/licenses/LICENSE-2.0") } }
        }
    }
}
val jvmTests = kotlin.targets.getByName("jvm").compilations.getByName("test")
val testFiles = jvmTests.output.allOutputs + configurations.getByName("jvmTestRuntimeClasspath")

val contractTest by tasks.registering(JavaExec::class) {
    dependsOn("jvmTestClasses", "jvmJar")
    classpath(tasks.named("jvmJar"), testFiles)
    mainClass.set("io.restfs.sdk.ContractKt")
}
tasks.named("jvmTest") { dependsOn(contractTest) }
tasks.register("integrationClasspath") {
    dependsOn("jvmTestClasses", "jvmJar")
    doLast { file("build/classpath.txt").writeText(testFiles.asPath) }
}
