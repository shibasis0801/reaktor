import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Compose
import dev.shibasis.dependeasy.model.Targets

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.devtools.compose", targets = Targets.All, ui = Compose()) {
    dependencies {
        common {
            api(Reaktor.Devtools, Reaktor.SurfaceCompose)
            api(Versions.Compose.Runtime)
            api(Versions.Compose.Ui)
            commonCoroutines()
        }
        android {
            implementation(Versions.Android.Activity)
        }
    }
}
