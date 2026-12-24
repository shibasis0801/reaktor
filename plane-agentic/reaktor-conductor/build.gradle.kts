import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.configuration.ReaktorTests
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.testing.Suite

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.conductor", targets = Targets.All) {
    dependencies {
        common {
            api(Reaktor.GraphRuntime, Reaktor.Actor, Reaktor.WorkGraph)
            api(Reaktor.Work)
            commonCoroutines()
            commonSerialization(protobuf = false)
        }
        jvm {
            api(Reaktor.Mcp, Reaktor.Db)
            implementation(Reaktor.Io)
            implementation(Versions.Data.SqlDelightSQLite)
        }
    }
    val unit by tests(Suite.Jvm, environment = ReaktorTests.Conductor)
}
