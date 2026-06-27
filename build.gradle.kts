import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
    id("org.jetbrains.changelog")
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    // IntelliJ Platform Gradle Plugin Dependencies Extension
    // https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        // NOTE: pin this to the IntelliJ Platform build your Android Studio is actually
        // built on (Help > About in Android Studio shows it), or to a current IntelliJ
        // IDEA Community version if you're developing/running this in plain IntelliJ IDEA.
        intellijIdea("2024.3.1")

        // Pulls in the Kotlin plugin's PSI classes (KtNamedFunction, KtCallExpression, etc.)
        // so the analyzer can walk Kotlin/Compose source.
        bundledPlugin("org.jetbrains.kotlin")

        testFramework(TestFrameworkType.Platform)
    }
}

tasks {
    withType<JavaCompile> {
        sourceCompatibility = "21"
        targetCompatibility = "21"
    }
    withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        }
    }

    signPlugin {
        certificateChain.set(file("chain.crt").readText())
        privateKey.set(file("private.pem").readText())
        password.set("pankaj1207")
    }
}
