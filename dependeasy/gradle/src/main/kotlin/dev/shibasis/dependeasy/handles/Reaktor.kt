package dev.shibasis.dependeasy.handles

import dev.shibasis.dependeasy.model.BuildHandle
import dev.shibasis.dependeasy.model.ModuleHandle
import dev.shibasis.dependeasy.model.OutputKind
import dev.shibasis.dependeasy.model.Workspace
import dev.shibasis.dependeasy.planes.ReaktorPlanes
import org.gradle.api.GradleException
import org.gradle.api.Project
import java.io.File

object Reaktor {
    val build = BuildHandle("reaktor", "dev.shibasis")
    val Core = ModuleHandle(build, "reaktor-core")
    val V3 = ModuleHandle(build, "reaktor-v3")
    val State = ModuleHandle(build, "reaktor-state")
    val Exemplar = ModuleHandle(build, "reaktor-exemplar")
    val Code = ModuleHandle(build, "reaktor-code")
    val Rffi = ModuleHandle(build, "reaktor-rffi")
    val Ffi = ModuleHandle(build, "reaktor-ffi")
    val Struct = ModuleHandle(build, "reaktor-struct")
    val Ksp = ModuleHandle(build, "reaktor-ksp")
    val CompilerPlugin = ModuleHandle(build, "reaktor-compiler-plugin")
    val Io = ModuleHandle(build, "reaktor-io")
    val Db = ModuleHandle(build, "reaktor-db")
    val Ui = ModuleHandle(build, "reaktor-ui")
    val CodeEditor = ModuleHandle(build, "reaktor-code-editor")
    val Tactile = ModuleHandle(build, "reaktor-tactile")
    val Surface = ModuleHandle(build, "reaktor-surface")
    val SurfaceCompose = ModuleHandle(build, "reaktor-surface-compose")
    val Auth = ModuleHandle(build, "reaktor-auth")
    val AuthCore = ModuleHandle(build, "reaktor-auth-core")
    val AuthContract = ModuleHandle(build, "reaktor-auth-contract")
    val Media = ModuleHandle(build, "reaktor-media")
    val Playback = ModuleHandle(build, "reaktor-playback")
    val Pdf = ModuleHandle(build, "reaktor-pdf")
    val PdfBox = ModuleHandle(build, "reaktor-pdf-box")
    val Notification = ModuleHandle(build, "reaktor-notification")
    val NotificationFcm = ModuleHandle(build, "reaktor-notification-fcm")
    val NotificationSealed = ModuleHandle(build, "reaktor-notification-sealed")
    val NotificationListener = ModuleHandle(build, "reaktor-notification-listener")
    val NotificationService = ModuleHandle(build, "reaktor-notification-service")
    val Widget = ModuleHandle(build, "reaktor-widget")
    val NotificationFramework = dev.shibasis.dependeasy.model.AppleFrameworkSpec(NotificationService, "ReaktorNotifications")
    val GraphPort = ModuleHandle(build, "reaktor-graph-port")
    val GraphRuntime = ModuleHandle(build, "reaktor-graph-runtime")
    val Actor = ModuleHandle(build, "reaktor-actor")
    val Graph = ModuleHandle(build, "reaktor-graph")
    val Service = ModuleHandle(build, "reaktor-service")
    val Crypto = ModuleHandle(build, "reaktor-crypto")
    val Telemetry = ModuleHandle(build, "reaktor-telemetry")
    val Performance = ModuleHandle(build, "reaktor-performance")
    val Analytics = ModuleHandle(build, "reaktor-analytics")
    val Location = ModuleHandle(build, "reaktor-location")
    val Sensors = ModuleHandle(build, "reaktor-sensors")
    val Health = ModuleHandle(build, "reaktor-health")
    val Work = ModuleHandle(build, "reaktor-work")
    val WorkGraph = ModuleHandle(build, "reaktor-work-graph")
    val Docs = ModuleHandle(build, "reaktor-docs")
    val ComposeFlow = ModuleHandle(build, "compose-flow")
    val Blueprint = ModuleHandle(build, "reaktor-blueprint")
    val Cloudflare = ModuleHandle(build, "reaktor-cloudflare")
    val Mcp = ModuleHandle(build, "reaktor-mcp")
    val Web = ModuleHandle(build, "reaktor-web")
    val Google = ModuleHandle(build, "reaktor-google")
    val Secrets = ModuleHandle(build, "reaktor-secrets")
    val Security = ModuleHandle(build, "reaktor-security")
    val Unlock = ModuleHandle(build, "reaktor-unlock")
    val Gate = ModuleHandle(build, "reaktor-gate")
    val Hitl = ModuleHandle(build, "reaktor-hitl")
    val Devices = ModuleHandle(build, "reaktor-devices")
    val Databases = ModuleHandle(build, "reaktor-databases")
    val Cluster = ModuleHandle(build, "reaktor-cluster")
    val Devtools = ModuleHandle(build, "reaktor-devtools")
    val DevtoolsCompose = ModuleHandle(build, "reaktor-devtools-compose")
    val Idb = ModuleHandle(build, "reaktor-idb")
    val Conductor = ModuleHandle(build, "reaktor-conductor")
    val Cloud = ModuleHandle(build, "reaktor-cloud")
    val modules = listOf(Core, V3, State, Exemplar, Code, Rffi, Ffi, Struct, Ksp, CompilerPlugin, Io, Db, Ui, CodeEditor, Tactile, Surface, SurfaceCompose,
        Auth, AuthCore, AuthContract, Media, Pdf, PdfBox, Notification, NotificationFcm, NotificationService, GraphPort, GraphRuntime, Actor, Graph,
        Service, Crypto, Telemetry, Performance, Analytics, Location, Sensors, Health, Work, WorkGraph, Docs, ComposeFlow, Blueprint,
        Cloudflare, Mcp, Web, Google, Secrets, Security, Cluster, Devtools, DevtoolsCompose, Idb, Conductor, Cloud,
        Gate, Hitl, Devices, Databases, Playback, NotificationSealed, NotificationListener, Unlock, Widget)

    internal fun placementProblems(): List<String> = ReaktorPlanes.problems() + listOfNotNull(
        modules.map { it.name }.filter { ReaktorPlanes.placement(it) == null }.takeIf { it.isNotEmpty() }
            ?.let { "catalogued without a plane, visibility and stage: $it" })

    internal fun placedAhead(): List<String> = ReaktorPlanes.modules.map { it.module } - modules.map { it.name }.toSet()

    internal fun check(project: Project) {
        if (project.rootProject === project && project.name == build.name) {
            placementProblems().takeIf { it.isNotEmpty() }?.let {
                throw GradleException("The plane table differs from the Reaktor catalog: ${it.joinToString("; ")}")
            }
            placedAhead().takeIf { it.isNotEmpty() }
                ?.let { project.logger.warn("The plane table places modules the Reaktor catalog does not list yet: $it") }
            project.gradle.projectsEvaluated {
                val declared = modules.map { it.path }.toSet()
                val included = project.subprojects.map { it.path }.toSet()
                val roles = Workspace.entries.map { "${OutputKind.WorkspaceCompletion.name}:${it.name}" }.toSet()
                val uncatalogued = project.subprojects.filter { it.path !in declared }.filterNot { component ->
                    component.configurations.any { it.isCanBeConsumed && it.attributes.getAttribute(OutputAttribute) in roles }
                }.map { it.path }.toSet()
                if ((declared - included).isNotEmpty() || uncatalogued.isNotEmpty())
                    throw GradleException("Reaktor catalog differs from settings includes: missing=${declared - included}, uncatalogued=$uncatalogued")
            }
        }
    }
}

fun ModuleHandle.directory(root: File): File =
    if (build.name == ReaktorPlanes.build) ReaktorPlanes.directory(root, name) else root.resolve(name)

object Dependeasy { val build = BuildHandle("dependeasy", "dev.shibasis.dependeasy") }
