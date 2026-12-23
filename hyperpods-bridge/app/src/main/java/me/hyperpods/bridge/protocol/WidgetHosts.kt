package me.hyperpods.bridge.protocol

/** Official MAML hosts. Broadcast destinations and patch roots must stay together. */
object WidgetHosts {
    // The supported Xiaomi MAML resource roots belong to the primary user.
    const val USER_ID = 0
    data class Host(val packageName: String, val resourceRoot: String, val title: String, val englishTitle: String) {
        fun label(english: Boolean = false) = if (english) englishTitle else title
    }

    val HOME = Host("com.miui.home", "/data/user_de/0/com.miui.home/files/maml/res/0", "主屏", "Home screen")
    val ASSISTANT = Host("com.miui.personalassistant", "/data/user/0/com.miui.personalassistant/files/maml/res/0", "负一屏", "App vault")
    val ALL = listOf(HOME, ASSISTANT)
}
