plugins {
    kotlin("jvm") version "2.4.21"
    application
}

group = "cat.inslaferreria"
version = "1.0.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

// Classe principal per defecte: el Servidor Central Broker.
application {
    mainClass.set("cat.inslaferreria.tello.server.BrokerMainKt")
}

// El contracte OpenAPI (API-First) viu a /api i s'empaqueta dins del jar
// perque el servidor HTTP el pugui servir a /api/v1/openapi.yaml.
tasks.processResources {
    from("api") {
        into("openapi")
    }
}

// La sortida dels programes passa per Gradle abans d'arribar a la consola. Si la JVM
// escriu amb la codificacio de Windows (Cp1252), Gradle no la sap llegir i els accents
// surten com a simbols estranys. Forcem UTF-8 a tots els programes que s'executen.
tasks.withType<JavaExec>().configureEach {
    jvmArgs("-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
}

// Tots els programes s'executen des de l'arrel del projecte perque
// comparteixin la carpeta data/ (usuaris, magatzems de claus TLS...).
tasks.named<JavaExec>("run") {
    workingDir = rootDir
    standardInput = System.`in`
}

tasks.register<JavaExec>("runClient") {
    group = "application"
    description = "Executa l'aplicacio client (consola) del Tello Mission Control Hub."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("cat.inslaferreria.tello.client.ClientMainKt")
    workingDir = rootDir
    standardInput = System.`in`
}

tasks.register<JavaExec>("runSimulator") {
    group = "application"
    description = "Executa el simulador UDP del Tello de manera independent."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("cat.inslaferreria.tello.simulator.TelloSimulatorKt")
    workingDir = rootDir
}

tasks.test {
    useJUnitPlatform()
}
