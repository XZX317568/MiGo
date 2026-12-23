package v4
import android.os.Bundle
import android.widget.FrameLayout
open class b : miuix.appcompat.app.AppCompatActivity() {
    lateinit var page: com.android.mms.ui.u2
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(FrameLayout(this).apply { id = 0x7f070001 })
        page = com.android.mms.ui.u2().apply {
            arguments = Bundle().apply { putParcelable("KEY_EXTRA_INTENT", intent) }
        }
        supportFragmentManager.beginTransaction().add(0x7f070001, page).commitNow()
    }
}
