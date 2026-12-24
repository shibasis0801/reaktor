import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.*
import dev.shibasis.dependeasy.model.Targets

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.db", targets = Targets.All) {
    val resources by webResources()
    val packageSources by webPackage("ts")
    val generateBindings by bindings()
    val buildTypeScript by typescript(directory = "ts", configuration = "tsconfig.json", output = "dist", kotlin = listOf(kotlinJsLibrary(Reaktor.Db)))
    dependencies {
        common {
            api(Reaktor.Io)
            api(Reaktor.GraphRuntime)
            api(Reaktor.Actor)
            api(Versions.Data.SqlDelight)
            api(Versions.Data.Apollo)
            implementation(Versions.Kotlin.ImmutableCollections)
        }
        web {
            api(Versions.Data.SqlDelightWeb)
            npm("@sqlite.org/sqlite-wasm", Versions.SQLiteWasm)
        }
        android {
            implementation(Versions.Android.SQLite)
            api(Versions.Data.SqlDelightAndroid)
        }
        apple { api(Versions.Data.SqlDelightNative) }
        jvm {
            implementation(Versions.Data.SqlDelightJdbc)
            implementation(Versions.Data.SqlDelightSQLite)
            api(Reaktor.Service)
            api(Versions.Data.Neo4j)
            implementation(Versions.Kotlin.CoroutinesJdk8)
            api(Versions.Data.Exposed)
            api(Versions.Data.ExposedJdbc)
            api(Versions.Data.Postgres)
            api(Versions.Data.Postgis)
        }
    }
}
