package io.github.franc417.mesh

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Termux sends what a quiet command printed here (see [TermuxBridge.run]). */
class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(EXTRA_ID, -1)
        if (id < 0) return
        val bundle = intent.getBundleExtra("result")
        val result = TermuxBridge.Result(
            exitCode = bundle?.getInt("exitCode", -1) ?: -1,
            stdout = bundle?.getString("stdout").orEmpty(),
            stderr = bundle?.getString("stderr").orEmpty(),
            error = bundle?.getString("errmsg").orEmpty(),
        )
        TermuxBridge.deliver(id, result)
    }

    companion object {
        const val EXTRA_ID = "mesh_request_id"
    }
}
