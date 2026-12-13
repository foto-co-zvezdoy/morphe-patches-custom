import org.gradle.api.tasks.compile.JavaCompile

extension {
    name = "extensions/youtube-smartutils.mpe"
}

android {
    namespace = "app.morphe.extension.smartutils"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

val youtubeCompileReleaseJavaWithJavac = rootProject.project(":extensions:youtube")
    .tasks.named("compileReleaseJavaWithJavac", JavaCompile::class.java)

// AGP creates unit-test tasks only for the test build type (debug), so there is no
// testReleaseUnitTest task. This alias runs the same unit tests under the release name.
tasks.register("testReleaseUnitTest") {
    dependsOn("testDebugUnitTest")
}

val youtubeApiJar = tasks.register<Jar>("youtubeApiJar") {
    dependsOn(youtubeCompileReleaseJavaWithJavac)
    archiveFileName.set("youtube-api-stub.jar")
    destinationDirectory.set(layout.buildDirectory.dir("tmp"))
    from(youtubeCompileReleaseJavaWithJavac.flatMap { it.destinationDirectory })
}

dependencies {
    compileOnly(libs.annotation)
    compileOnly(libs.morphe.extensions.library)
    compileOnly(project(":extensions:shared:library"))
    compileOnly(project(":extensions:shared-youtube:library"))
    compileOnly(files(youtubeApiJar))

    testImplementation(libs.junit)
    testImplementation(libs.annotation)
    testImplementation(libs.morphe.extensions.library)
    testImplementation(project(":extensions:shared:library"))
    testImplementation(project(":extensions:shared-youtube:library"))
    testImplementation(files(youtubeApiJar))
}
