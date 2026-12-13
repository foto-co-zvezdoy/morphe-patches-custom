import org.gradle.api.tasks.compile.JavaCompile

extension {
    name = "extensions/youtube-hidewatched.mpe"
}

android {
    namespace = "app.morphe.extension.hidewatched"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Unit tests run against the release variant (the only variant shipped in the .mpe),
    // which also provides the testReleaseUnitTest task.
    testBuildType = "release"

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

val youtubeApiJar by tasks.registering(Jar::class) {
    val youtubeCompileTask = project(":extensions:youtube").tasks.named<JavaCompile>("compileReleaseJavaWithJavac")
    dependsOn(youtubeCompileTask)
    archiveFileName.set("youtube-api-stub.jar")
    destinationDirectory.set(layout.buildDirectory.dir("tmp"))
    from(youtubeCompileTask.flatMap { it.destinationDirectory })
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
