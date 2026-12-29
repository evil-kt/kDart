plugins {
    kotlin("jvm") version "2.5.0"
    application
}

group = "dev.evilkt"
version = "0.1.0-SNAPSHOT"

repositories { mavenCentral() }
kotlin { jvmToolchain(21) }
sourceSets.main { resources.srcDir("flutter/dsl") }
dependencies {
    implementation("com.evil-kt.kmr:jvm")
    implementation("com.evil-kt.kmr:compiler")
    implementation("com.evil-kt.kmr:type")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation(kotlin("compiler-embeddable"))
    testImplementation(kotlin("test"))
}
application {
    mainClass.set("dev.evilkt.kdart.MainKt")
    applicationName = "kdart"
}
