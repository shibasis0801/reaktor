import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Compose
import dev.shibasis.dependeasy.model.Targets

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.code.editor", targets = Targets.All, ui = Compose()) {
    dependencies {
        common {
            api(Reaktor.Code, Reaktor.State)
            implementation(Reaktor.Core, Reaktor.Ui)
        }
        commonTest { implementation(Versions.Compose.UiTest) }
        jvmTest { implementation(Reaktor.Performance) }
    }
}
