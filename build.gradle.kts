import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.kotlin)
    alias(libs.plugins.kotlinPluginSerialization) apply false
    alias(libs.plugins.shadowJar) apply false
    `maven-publish`
}

// Shadow 9 stable dropped the TaskContainer.shadowJar accessor that 9.0.0-beta12 shipped
val TaskContainer.shadowJar: TaskProvider<ShadowJar> get() = named<ShadowJar>("shadowJar")

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jetbrains.kotlin.plugin.serialization")
    apply(plugin = "com.gradleup.shadow")
    apply(plugin = "maven-publish")

    // Java 17 is what the README promises. Without a pinned target the jar inherits the version of the
    // JDK that builds it, and one built with 21 does not load on a Java 17 server.
    tasks.withType<JavaCompile>().configureEach {
        options.release = 17
    }
    extensions.configure<KotlinJvmProjectExtension> {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
            freeCompilerArgs.add("-Xjdk-release=17")
            allWarningsAsErrors = true
        }
    }
    // Test teardowns drop the result of runCatching on purpose.
    tasks.named<KotlinJvmCompile>("compileTestKotlin") {
        compilerOptions.freeCompilerArgs.add("-Xwarning-level=RETURN_VALUE_NOT_USED:disabled")
    }

    tasks.shadowJar {
        mergeServiceFiles()

        exclude("arc/**")
        exclude("mindustry/**")
        exclude("server/**")

        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
        exclude("META-INF/proguard/**", "META-INF/com.android.tools/**")
        exclude("META-INF/maven/**", "META-INF/native-image/**", "META-INF/rewrite/**")
        exclude("META-INF/README*", "META-INF/CHANGELOG")
        exclude("META-INF/services/com.google.devtools.ksp.processing.SymbolProcessorProvider")
        exclude("META-INF/services/javax.annotation.processing.Processor")
        exclude("META-INF/services/reactor.blockhound.integration.BlockHoundIntegration")
        exclude("META-INF/services/io.micrometer.context.ContextAccessor")
        exclude("META-INF/*.kotlin_module")
        exclude("module-info.class", "META-INF/versions/**/module-info.class")
        exclude("arc64.dll", "libarc64.so", "libarcarm64.so", "libarc64.dylib", "libarcarm64.dylib")

        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        filesMatching("META-INF/services/**") {
            duplicatesStrategy = DuplicatesStrategy.INCLUDE
        }

        dependencies {
            exclude(dependency("Anuken:Mindustry:.*"))
        }

        minimize {
            exclude(dependency("org.jetbrains.exposed:.*:.*"))
            exclude(dependency("io.r2dbc:.*:.*"))
            exclude(dependency("org.postgresql:.*:.*"))
            exclude(dependency("io.asyncer:.*:.*"))
            exclude(dependency("org.mariadb:.*:.*"))
            exclude(dependency("org.mariadb.jdbc:.*:.*"))
            exclude(dependency("io.projectreactor:.*:.*"))
            exclude(dependency("io.ktor:.*:.*"))
            exclude(dependency("org.jetbrains.kotlinx:kotlinx-serialization.*:.*"))
            exclude(dependency("org.flywaydb:.*:.*"))
            exclude(dependency("com.fasterxml.jackson.*:.*:.*"))
            exclude(dependency("org.jetbrains.kotlin:kotlin-stdlib.*:.*"))
            exclude(dependency("org.jetbrains.kotlin:kotlin-reflect:.*"))
            exclude(dependency("org.jetbrains.kotlinx:kotlinx-coroutines.*:.*"))
            exclude(dependency("com.charleskorn.kaml:.*:.*"))
            exclude(dependency("it.krzeminski:.*:.*"))
        }
    }

    publishing {
        publications {
            create<MavenPublication>("maven") {
                groupId = "essentials"
                artifactId = project.name.lowercase()
                version = "1.0.0"

                from(components["java"])
            }
        }
    }
}
