package me.hyperpods.bridge.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.transparency.*

/** Non-exported, in-process experiment. Every foreground entry starts disabled. */
class TransparencyTuningActivity : AppCompatActivity() {
    private lateinit var content: TransparencyTuningView
    private var controller: TransparencyTuningController? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scaffold = IosSubpageScaffold(this).apply {
            setTitle(R.string.transparency_title)
            onBack = { finish() }
        }
        content = TransparencyTuningView(this).apply {
            onRead = {
                if (controller == null) attachController()
                controller?.read()
            }
            onDisable = { controller?.disable() }
            onEdit = { controller?.edit(it) }
        }
        // The view still pads itself (it must remain safe when a test instantiates it
        // directly), so clear the scroll content padding the scaffold would double-apply.
        content.setPadding(0, 0, 0, 0)
        scaffold.content.addView(content)
        setContentView(scaffold)
    }

    override fun onStart() {
        super.onStart()
        attachController()
    }

    private fun attachController() {
        controller?.close()
        val current = TransparencyTuningEndpoint.open()
        controller = current
        if (current == null) content.render(TransparencyTuningState(TransparencyPhase.UNAVAILABLE, failure = TransparencyFailure.UNAVAILABLE))
        current?.observe { state ->
            main.post { if (controller === current && !isFinishing && !isDestroyed) content.render(state) }
        }
    }

    override fun onStop() {
        val old = controller
        controller = null
        old?.close()
        main.removeCallbacksAndMessages(null)
        super.onStop()
    }
}
