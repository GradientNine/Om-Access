import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/* the camera protocol: plain Kotlin on java.net / java.io only, no other libraries, so the same code runs in the
   Android app and on any JVM (the cli). bytecode for Java 17, which Android's toolchain accepts */
plugins { kotlin("jvm") }

java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    testImplementation(kotlin("test"))
}
tasks.test { useJUnitPlatform() }
