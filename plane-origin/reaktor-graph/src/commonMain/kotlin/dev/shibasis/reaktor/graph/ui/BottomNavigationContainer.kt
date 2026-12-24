package dev.shibasis.reaktor.graph.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.material3.Icon
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.ContainerNode
import dev.shibasis.reaktor.io.network.RoutePattern
import dev.shibasis.reaktor.portgraph.port.provides
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow

interface Navigable {
    val key: String
    val label: String
    val icon: ImageVector
}

typealias BottomNavigable = Navigable

data class ChildGraph(
    val graph: Graph,
    override val key: String,
    override val label: String,
    override val icon: ImageVector
): Navigable


interface Controller {
    val selected: MutableStateFlow<String>
}

open class BottomNavigationContainer(
    graph: Graph,
    pattern: String,
    val children: Map<String, ChildGraph>,
    initialSelection: String,
    val bottomNavKeys: Set<String> = children.keys
): ContainerNode(
    graph, pattern,
    ArrayList(children.values.map { it.graph })
), ComposeContainer {
    val selected = MutableStateFlow(initialSelection)

    override val changes: List<Flow<*>> get() = listOf(activeGraphIndex, selected)

    override fun shows(graph: Graph): Boolean = children[selected.value]?.graph == graph

    override fun labelOf(graph: Graph): String =
        children.entries.firstOrNull { it.value.graph == graph }?.let { (key, child) -> child.label.ifBlank { key } }
            ?: super.labelOf(graph)

    var topBar: (@Composable (selectedKey: String, isAtRoot: Boolean) -> Unit)? = null

    /**
     * Replaces the default Material [NavigationBar]. Receives the selected key, the tabs to show,
     * and the callback to switch tab, so an app can render its own bar without reimplementing the
     * container. Null keeps the default.
     */
    var bottomBar: (@Composable (
        selectedKey: String,
        tabs: Map<String, ChildGraph>,
        onSelect: (String) -> Unit,
    ) -> Unit)? = null

    val controller by provides<Controller>(object: Controller {
        override val selected = this@BottomNavigationContainer.selected
    })

    fun select(key: String) {
        if (selected.value == key) return
        val child = children[key] ?: return
        if (!activate(child.graph)) selected.value = key
    }

    override fun activate(graph: Graph): Boolean {
        val activated = super.activate(graph)
        if (activated) {
            val index = activeGraphIndex.value
            val key = children.keys.elementAtOrNull(index)
            if (key != null) {
                selected.value = key
            }
        }
        return activated
    }

    @Composable
    override fun Content(renderer: @Composable (graph: Graph, isFocused: Boolean) -> Unit) {
        val contract = controller.impl

        val selected by contract.selected.collectAsState()
        val activeGraph = children[selected] ?: throw IllegalStateException("selected key is invalid")

        val entries by activeGraph.graph.backStack.entries.collectAsState()
        val isAtRoot = entries.size <= 1

        val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
        val isKeyboardVisible = imeBottom > 0

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = { if (isAtRoot) topBar?.invoke(selected, isAtRoot) },
            bottomBar = {
                if (!isKeyboardVisible && isAtRoot) {
                    val tabs = children.filter { it.key in bottomNavKeys }
                    val onSelect: (String) -> Unit = { select(it) }
                    val custom = bottomBar
                    if (custom != null) {
                        custom(selected, tabs, onSelect)
                    } else {
                        NavigationBar {
                            tabs.forEach { (key, value) ->
                                NavigationBarItem(
                                    selected = (selected == key),
                                    onClick = { onSelect(key) },
                                    icon = { Icon(value.icon, value.label) },
                                    label = { Text(value.label, style = MaterialTheme.typography.bodyMedium) }
                                )
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .padding(innerPadding)
                    .fillMaxSize()
            ) {
                children.forEach { (childKey, child) ->
                    key(child.graph.id) {
                        if (childKey == selected) {
                            renderer(child.graph, true)
                        }
                    }
                }
            }
        }
    }
}
