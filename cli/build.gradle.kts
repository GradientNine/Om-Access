import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/* a command-line front end to core, for trying the protocol against the fake camera (sim/) or a real one from a computer */
plugins { kotlin("jvm"); application }

java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies { implementation(project(":core")) }
application { mainClass.set("app.omaccess.cli.MainKt") }
