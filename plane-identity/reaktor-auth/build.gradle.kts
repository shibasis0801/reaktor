import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.*
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.server.springWebFlux

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.auth", targets = Targets.All) {
    val packageSources by webPackage("ts")
    val buildTypeScript by typescript(directory = "ts", configuration = "tsconfig.json", output = "dist", kotlin = listOf(kotlinJsLibrary(Reaktor.Auth)))
    dependencies {
        common {
            api(Reaktor.AuthCore, Reaktor.AuthContract, Reaktor.Graph, Reaktor.Service, Reaktor.Db, Reaktor.Io)
            api(Versions.Data.Jwt)
        }
        android {
            implementation(Versions.Android.Credentials)
            implementation(Versions.Android.CredentialsPlayServices)
            implementation(Versions.Android.GoogleId)
            implementation(Versions.Android.GoogleAuth)
        }
        jvm {
            springWebFlux()
            implementation(Versions.Native.Jna)
            api(Versions.Server.OAuth)
            api(Versions.Server.Security)
            api(Versions.Data.Exposed)
            api(Versions.Data.ExposedJdbc)
            api(Versions.Data.ExposedJson)
            api(Versions.Data.Postgres)
            api(Versions.Kotlin.Reflect)
        }
        jvmTest {
            implementation(Reaktor.Cloud)
            implementation(Versions.Data.H2)
        }
    }
}
