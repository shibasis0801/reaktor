package dev.shibasis.dependeasy.versions

import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.toolchain.ToolchainVersions

object DataLibraries {
    const val OkHttp = "com.squareup.okhttp3:okhttp:${Versions.OkHttp}"
    const val Okio = "com.squareup.okio:okio:${Versions.Okio}"
    const val PdfBox = "org.apache.pdfbox:pdfbox:3.0.8"
    const val Toml = "org.tomlj:tomlj:${Versions.Tomlj}"
    const val SQLiteJdbc = "org.xerial:sqlite-jdbc:3.54.1.0"
    const val Apollo = "com.apollographql.apollo:apollo-runtime:${Versions.Apollo}"
    const val Exposed = "org.jetbrains.exposed:exposed-core:${Versions.Exposed}"
    const val ExposedJdbc = "org.jetbrains.exposed:exposed-jdbc:${Versions.Exposed}"
    const val ExposedJson = "org.jetbrains.exposed:exposed-json:${Versions.Exposed}"
    const val Gson = "com.google.code.gson:gson:2.15.0"
    const val H2 = "com.h2database:h2:2.5.252"
    const val Jwt = "com.appstractive:jwt-kt:1.3.2"
    const val Koin = "io.insert-koin:koin-core:${Versions.Koin}"
    const val MockWebServer = "com.squareup.okhttp3:mockwebserver:5.5.1"
    const val Neo4j = "org.neo4j.driver:neo4j-java-driver:6.4.0"
    const val Postgis = "io.github.sebasbaumh:postgis-java-ng:25.1.1"
    const val Postgres = dev.shibasis.dependeasy.toolchain.BuildLibraries.Postgres
    const val SqlDelight = "app.cash.sqldelight:runtime:${Versions.SQLDelight}"
    const val SqlDelightAndroid = "app.cash.sqldelight:android-driver:${Versions.SQLDelight}"
    const val SqlDelightJdbc = "app.cash.sqldelight:jdbc-driver:${Versions.SQLDelight}"
    const val SqlDelightNative = "app.cash.sqldelight:native-driver:${Versions.SQLDelight}"
    const val SqlDelightSQLite = "app.cash.sqldelight:sqlite-driver:${Versions.SQLDelight}"
    const val SqlDelightWeb = "app.cash.sqldelight:web-worker-driver:${Versions.SQLDelight}"
}
