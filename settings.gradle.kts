pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "kDart"
if (providers.gradleProperty("ideaHome").isPresent) include("ide:intellij")
val kmrDir = file(providers.gradleProperty("kmrDir").getOrElse("../kmr"))
require(kmrDir.resolve("settings.gradle.kts").isFile) {
    "Clone https://github.com/evil-kt/kmr next to kDart or set -PkmrDir=/path/to/kmr (looked in $kmrDir)"
}
includeBuild(kmrDir) {
    name = "kmr"
    dependencySubstitution {
        if (providers.gradleProperty("ideaHome").isPresent)
            substitute(module("com.evil-kt.kmr:intellij")).using(project(":ide:intellij"))
        substitute(module("com.evil-kt.kmr:jvm")).using(project(":compiler:jvm"))
        substitute(module("com.evil-kt.kmr:compiler")).using(project(":compiler"))
        substitute(module("com.evil-kt.kmr:type")).using(project(":type"))
    }
}
