plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
}

kotlin {
    jvm()

    sourceSets {
        val jvmMain by getting {
            dependencies {
                implementation(project(":kernel"))
                implementation(project(":api"))
                implementation(project(":storage"))
                implementation(project(":identity"))
                implementation(project(":executor"))
                implementation(project(":broker"))
                implementation(project(":mcp-broker"))
                implementation(project(":mcp-core"))
                implementation(project(":capability"))
                implementation(project(":filesystem"))
                implementation(project(":git"))
                implementation(project(":shell"))
                implementation(project(":prompt"))
                implementation(project(":knowledge"))
                implementation(project(":memory"))
                implementation(project(":routing"))
                implementation(project(":http"))
                implementation(project(":amp"))
                implementation(project(":vault"))
                implementation(project(":settings"))
                implementation(project(":retention"))
                implementation(project(":worker"))
                implementation(project(":intent"))
                implementation(project(":bridge"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
                implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
                implementation("app.cash.sqldelight:runtime:2.0.2")
                implementation("org.eclipse.jgit:org.eclipse.jgit:7.1.0.202411261347-r")
            }
        }
    }

    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}
