import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    // Fails the build if patch code uses JDK APIs that do not exist on Android.
    alias(libs.plugins.animalsniffer)
}

group = "app.morphe"

patches {
    about {
        name = providers.gradleProperty("patchesName").getOrElse("Yandex VOT Patches")
        description = "Yandex cloud voice-over translation for YouTube"
        source = "https://github.com/confeden/Nova-Video-Translate"
        author = "Nova VOT"
        contact = "na"
        website = "https://github.com/confeden/Nova-Video-Translate"
        license = "GNU General Public License v3.0, with additional GPL section 7 requirements"
    }
}

// Separate configuration so gson is available at runtime for the
// generatePatchesList task but never bundled into the APK.
val patchListGeneratorClasspath = configurations.create("patchListGeneratorClasspath")

// Resolve local composite build projects (smali, patcher) to jars for compilation,
// same as the runtime classpath. Otherwise, both the classes directory and the jar
// are passed to D8 by buildAndroid, and it fails with "Classpath type already present".
configurations.compileClasspath {
    attributes {
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Required due to smali, or build fails. Can be removed once smali is bumped.
    implementation(libs.guava)

    implementation(libs.morphe.patches.library)

    patchListGeneratorClasspath(libs.gson)

    // Android API stubs defined here.
    compileOnly(project(":patches:stub"))

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.protobuf.javalite)
    testRuntimeOnly(libs.junit.jupiter.engine)

    // Android API level 26 is the minimum API the patches are compiled for (see buildAndroid).
    signature(libs.android.api.signature) { artifact { type = "signature" } }
}

animalsniffer {
    // Only the main source set ships in the patches file.
    sourceSets = listOf(project.sourceSets["main"])
}

// The translated strings of addresources, converted to JSON at build time by the converter of
// addResourcesPatch, so patching only copies them. Each locale and app gets a file of its own.
val addResourcesJson = tasks.register<JavaExec>("addResourcesJson") {
    description = "Converts the translated addresources strings to JSON"

    val source = layout.projectDirectory.dir("src/main/resources/addresources")
    val output = layout.buildDirectory.dir("generated/addresources-json")
    inputs.dir(source)
    outputs.dir(output)

    // The compiled patches alone, as the main runtime classpath would need processResources.
    classpath = files(sourceSets["main"].output.classesDirs, configurations.runtimeClasspath)
    mainClass.set("app.morphe.patches.all.misc.resources.TranslationsJson")
    args(source.asFile.path, output.get().asFile.path)
}

sourceSets.main {
    kotlin {
        include(
            "app/morphe/patches/youtube/video/yandexvot/**",
            "app/morphe/patches/youtube/video/hidewatched/**",
            "app/morphe/patches/youtube/video/smartutils/**",
            "app/morphe/patches/youtube/shared/Constants.kt",
            "app/morphe/util/ResourceUtils.kt",
            // Required by the checkStringResources task (and the addResourcesJson converter):
            // CheckStringResourcesKt uses localesAll from AddResourcesPatch.kt.
            "app/morphe/patches/util/resource/**",
            "app/morphe/patches/all/misc/resources/AddResourcesPatch.kt",
        )
    }
}

// The upstream tests load main-source classes that are not part of this add-on bundle
// (all upstream patches are excluded by the sourceSet filter above), so they cannot
// compile here. Only tests of this bundle's own patches belong in this source set;
// extension unit tests live in the extension modules' src/test source sets.
sourceSets.test {
    kotlin {
        exclude(
            "app/morphe/patches/all/**",
            "app/morphe/patches/music/**",
            "app/morphe/patches/youtube/interaction/nativeplaylistqueue/**",
        )
    }
}

tasks {
    processResources {
        // Only ship resources needed for add-on bundle.
        include(
            "patches-bundle.png",
            "yandexvotbutton/**",
            "extensions/youtube-yandexvot.mpe",
            "extensions/youtube-hidewatched.mpe",
            "extensions/youtube-smartutils.mpe",
        )
    }

    test {
        useJUnitPlatform()
        dependsOn(":extensions:youtube:generateReleaseProto", ":extensions:youtube:compileReleaseJavaWithJavac")
    }

    register<JavaExec>("checkStringResources") {
        description = "Checks resource strings for invalid formatting"

        // Only the compiled patches and the raw string resources are needed. Using the full
        // main runtime classpath would run processResources, which builds and minifies all extensions.
        classpath = files(
            sourceSets["main"].output.classesDirs,
            configurations.runtimeClasspath,
            layout.projectDirectory.dir("src/main/resources"),
        )
        mainClass.set("app.morphe.patches.util.resource.CheckStringResourcesKt")
    }

    register<JavaExec>("generatePatchesList") {
        description = "Build patch with patch list"

        dependsOn(build)

        classpath = sourceSets["main"].runtimeClasspath + patchListGeneratorClasspath
        mainClass.set("app.morphe.util.PatchListGeneratorKt")
    }

    // The check task already runs it, but buildAndroid does not depend on check.
    named("buildAndroid") {
        dependsOn("animalsnifferMain")
    }

    // Used by gradle-semantic-release-plugin.
    publish {
        dependsOn("generatePatchesList")
    }
}
