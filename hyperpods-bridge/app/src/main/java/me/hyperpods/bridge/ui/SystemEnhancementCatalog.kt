package me.hyperpods.bridge.ui

import me.hyperpods.bridge.R

/**
 * 系统增强页与引导页共用的功能目录。
 * 所有功能均免费开放；实际可用状态由暂停偏好与宿主检测分别决定。
 */
internal object SystemEnhancementCatalog {

    enum class Category { APP_CORE, SYSTEM_ENHANCEMENTS }

    data class Item(val key: String, val titleRes: Int, val detailRes: Int)

    fun iconRes(item: Item): Int = when (item.key) {
        "system_bluetooth" -> R.drawable.hp_enhancement_bluetooth
        "system_securitycenter" -> R.drawable.hp_enhancement_battery
        "system_hub" -> R.drawable.hp_enhancement_hub
        "system_island" -> R.drawable.hp_enhancement_island
        "system_multidevice" -> R.drawable.hp_enhancement_multidevice
        else -> error("Missing system enhancement icon: ${item.key}")
    }

    fun tileColor(item: Item): Int = when (item.key) {
        "system_bluetooth" -> R.color.hp_tile_blue
        "system_securitycenter" -> R.color.hp_tile_green
        "system_hub" -> R.color.hp_tile_orange
        "system_island" -> R.color.hp_tile_indigo
        "system_multidevice" -> R.color.hp_tile_teal
        else -> error("Missing system enhancement tile color: ${item.key}")
    }

    data class Group(
        val category: Category,
        val titleRes: Int,
        val items: List<Item>,
        val productKey: String? = null
    )

    const val SYSTEM_ENHANCEMENTS_PRODUCT_KEY = "system_enhancements"

    val introductionRes: Int = R.string.enhanced_access_intro

    val groups: List<Group> = listOf(
        Group(
            category = Category.APP_CORE,
            titleRes = R.string.system_enhancements_app_free,
            items = listOf(
                Item(
                    key = "app_controls",
                    titleRes = R.string.system_enhancements_app_controls_title,
                    detailRes = R.string.enhanced_access_free_controls
                ),
                Item(
                    key = "app_connection",
                    titleRes = R.string.system_enhancements_app_connection_title,
                    detailRes = R.string.enhanced_access_free_connection
                ),
                Item(
                    key = "app_lid",
                    titleRes = R.string.system_enhancements_app_lid_title,
                    detailRes = R.string.enhanced_access_free_popup
                )
            )
        ),
        Group(
            category = Category.SYSTEM_ENHANCEMENTS,
            titleRes = R.string.enhanced_access_features,
            productKey = SYSTEM_ENHANCEMENTS_PRODUCT_KEY,
            items = listOf(
                Item(
                    key = "system_bluetooth",
                    titleRes = R.string.system_enhancements_system_bluetooth_title,
                    detailRes = R.string.system_enhancements_system_bluetooth_detail
                ),
                Item(
                    key = "system_securitycenter",
                    titleRes = R.string.system_enhancements_system_securitycenter_title,
                    detailRes = R.string.system_enhancements_system_securitycenter_detail
                ),
                Item(
                    key = "system_hub",
                    titleRes = R.string.system_enhancements_system_hub_title,
                    detailRes = R.string.system_enhancements_system_hub_detail
                ),
                Item(
                    key = "system_island",
                    titleRes = R.string.enhanced_setup_island,
                    detailRes = R.string.enhanced_setup_island_detail
                ),
                Item(
                    key = "system_multidevice",
                    titleRes = R.string.enhanced_setup_multi,
                    detailRes = R.string.enhanced_setup_multi_detail
                )
            )
        )
    )

    val enhancementItemKeys: List<String>
        get() = groups.first { it.category == Category.SYSTEM_ENHANCEMENTS }.items.map { it.key }

    val coreItemKeys: List<String>
        get() = groups.first { it.category == Category.APP_CORE }.items.map { it.key }
}
