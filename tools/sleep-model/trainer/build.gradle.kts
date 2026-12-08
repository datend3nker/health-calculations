plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}
kotlin { jvmToolchain(17) }
dependencies { implementation("tech.mmarca.healthcalculations:health-calculations") }
application {
    mainClass.set("TrainKt")
    applicationDefaultJvmArgs = listOf("-Xmx12g")
}
