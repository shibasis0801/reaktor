package dev.shibasis.dependeasy.server

import dev.shibasis.dependeasy.common.KotlinDependencies
import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.Configuration
import org.gradle.api.attributes.LibraryElements
import org.gradle.kotlin.dsl.invoke
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompileTool

class ServerConfiguration: Configuration<KotlinJvmTarget>() {
    var bytecode: Int = Versions.SDK.Java.asInt
}

fun KotlinMultiplatformExtension.server(
    configuration: ServerConfiguration.() -> Unit
) {
    val configure = ServerConfiguration().apply(configuration)

    jvm {
        configure.targetModifier(this)
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget(configure.bytecode.toString()))
            jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
        }
        compilations.configureEach {
            project.configurations.named(compileDependencyConfigurationName).configure {
                attributes.attribute(
                    LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                    project.objects.named(LibraryElements::class.java, LibraryElements.CLASSES),
                )
            }
            val compiledClasses = buildList<Any> {
                add(compileTaskProvider.flatMap { (it as KotlinCompileTool).destinationDirectory })
                compileJavaTaskProvider?.let { javaCompile ->
                    add(javaCompile.flatMap { it.destinationDirectory })
                }
            }
            output.classesDirs.setFrom(compiledClasses)
        }
    }

    sourceSets {
        jvmMain {
            configure.sourceSetModifier(this)
            dependencies {
                configure.dependencies(KotlinDependencies(this))
            }
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            configure.testDependencies(KotlinDependencies(this))
        }
    }
}
