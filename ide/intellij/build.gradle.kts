plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }
repositories { mavenCentral() }
val home = file(providers.gradleProperty("ideaHome").get())
val sdk = files(
    fileTree(home.resolve("lib")) {
        include("intellij.platform.*.jar", "intellij.libraries.gson.jar", "util*.jar", "annotations.jar",
            "intellij.libraries.kotlinx.coroutines.core.jar", "jps-model.jar")
    },
    home.resolve("plugins/java/lib/intellij.java.psi.jar"),
    fileTree(home.resolve("plugins/Kotlin/lib")) {
        include("*kotlin.compiler.common.jar", "kotlinc.kotlin-compiler-common.jar",
            "modules/intellij.libraries.kotlinc.analysis.api.jar")
    }
)
dependencies {
    compileOnly(sdk)
    testCompileOnly(sdk)
    testImplementation(kotlin("test"))
    testRuntimeOnly("com.google.code.gson:gson:2.15.0")
    testRuntimeOnly("com.evil-kt.kmr:intellij") { isTransitive = false }
    if (!home.resolve("plugins/Kotlin/lib/modules/intellij.libraries.kotlinc.analysis.api.jar").isFile)
        testCompileOnly(files(home.resolve("plugins/Kotlin/lib/kotlin-plugin.jar")))
    testCompileOnly(files(home.resolve("plugins/java/lib/modules/intellij.java.jar")))
    compileOnly("com.evil-kt.kmr:intellij") { isTransitive = false }
    testCompileOnly("com.evil-kt.kmr:intellij") { isTransitive = false }
}
tasks.register<Zip>("buildPlugin") {
    archiveFileName = "kDart.zip"
    destinationDirectory = layout.buildDirectory.dir("distributions")
    into("kDart/lib") { from(tasks.jar) }
}
tasks.register<Jar>("probeJar") {
    archiveFileName = "kdart-probe.jar"
    from(sourceSets.test.get().output)
    exclude("**/*Test*.class")
}

// Both products install the same pair. Keep the compiler in the isolated KMR worker.
tasks.register<Sync>("installers") {
    group = "distribution"
    val kmr = gradle.includedBuild("kmr")
    dependsOn("buildPlugin", kmr.task(":ide:intellij:buildPlugin"))
    from(kmr.projectDir.resolve("ide/intellij/build/distributions/kmr.zip"))
    from(layout.buildDirectory.file("distributions/kDart.zip"))
    into(rootProject.layout.buildDirectory.dir("ide-plugins"))
}
