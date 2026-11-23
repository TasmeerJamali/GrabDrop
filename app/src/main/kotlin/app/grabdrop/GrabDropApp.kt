package app.grabdrop

import android.app.Application
import android.content.Context
import app.grabdrop.data.AppSettings
import app.grabdrop.data.History
import app.grabdrop.net.NetworkMonitor
import app.grabdrop.net.NodeController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class GrabDropApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
    }
}

/** The app's long-lived objects, created once per process. */
class AppGraph(val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = AppSettings(app)
    val history = History(app, scope)
    val network = NetworkMonitor(app)
    val controller = NodeController(app, settings, history, network, scope)
}

val Context.graph: AppGraph get() = (applicationContext as GrabDropApp).graph
