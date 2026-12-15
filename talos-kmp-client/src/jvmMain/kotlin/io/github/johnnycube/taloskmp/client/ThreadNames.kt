package io.github.johnnycube.taloskmp.client

import okhttp3.Call
import okhttp3.EventListener
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * Takes the endpoint's host out of the names of OkHttp's threads. OkHttp names a thread for as long as it works for a
 * host: "OkHttp https://<host>/..." for a call, "OkHttp <host>" and the like for the tasks of a connection. It has no
 * switch for that, and every thread name can be read by whatever reads the process: a crash report, a profiler, the
 * event log of a phone.
 *
 * So the library renames the thread wherever its own code runs on it: the first interceptor (a call), the start of a
 * connect ([NeutralConnects]), every read and write of a connection's socket ([EndableSocket]). OkHttp puts the thread's
 * earlier name back when the work is done. TLS, SNI and the check of the server's name know nothing of this.
 *
 * What is left: a moment between OkHttp's naming and our code, and one idle thread. OkHttp runs "OkHttp <host> onSettings"
 * after the peer's SETTINGS frame, a task without a socket and so without our code. It takes no time, but its thread may
 * then be the one that waits for OkHttp's next timer, and keeps the name of its last task while it does: for minutes,
 * until OkHttp has the next task for it. There is one such thread in the process at most.
 */
internal object ThreadNames {
    const val CALL = "talos-kmp call"
    const val CONNECT = "talos-kmp connect"
    const val CONNECTION = "talos-kmp connection"

    /**
     * Renames the current thread to [neutral] when its name has [host] as OkHttp writes it: after a space, or in a URL.
     * Any other thread keeps its name: a socket is also written from threads that are not OkHttp's.
     */
    fun hide(host: String, neutral: String) {
        val thread = Thread.currentThread()
        val name = thread.name
        if (" $host" in name || "//$host" in name || "//[$host]" in name) thread.name = neutral
    }
}

/** A connect runs in a task of its own, named after the host; this is the first of our code in it. */
internal object NeutralConnects : EventListener() {
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        ThreadNames.hide(call.request().url.host, ThreadNames.CONNECT)
    }
}
