package miuix.appcompat.app

open class AppCompatActivity : androidx.fragment.app.FragmentActivity() {
    override fun onCreate(state: android.os.Bundle?) {
        val dark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        setTheme(if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(state)
    }
}
open class q0 : androidx.fragment.app.Fragment()
