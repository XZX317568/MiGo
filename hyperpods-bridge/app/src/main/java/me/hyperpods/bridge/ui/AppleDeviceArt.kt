package me.hyperpods.bridge.ui

import android.content.Context
import android.content.res.Resources
import android.graphics.*
import android.graphics.drawable.Drawable
import android.util.LruCache
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.R

/** One catalogue for App and injected hosts. Numbers are headset numbers, never Bluetooth names. */
internal object AppleDeviceArt {
    // Injected code can outlive its APK. Keep the entry name independent of its compiled ID.
    data class Spec(val product: Int, val productName: String, val case: Int? = null, val overEar: Boolean = false,
        val singleBattery: Boolean = overEar, val hasCaseBattery: Boolean = !singleBattery,
        val jpeg: Boolean = false, val left: Int = product, val right: Int = product,
        val confirmed: Boolean = true)
    private val entries = listOf(
        listOf("A1523", "A1722") to Spec(R.drawable.pair_airpods1, "pair_airpods1", R.drawable.pair_airpods1_case, left = R.drawable.pair_airpods1_left, right = R.drawable.pair_airpods1_right),
        listOf("A2032", "A2031") to Spec(R.drawable.pair_airpods2, "pair_airpods2", R.drawable.pair_airpods2_case, left = R.drawable.pair_airpods2_left, right = R.drawable.pair_airpods2_right),
        listOf("A2565", "A2564") to Spec(R.drawable.pair_airpods3, "pair_airpods3", R.drawable.pair_airpods3_case, left = R.drawable.pair_airpods3_left, right = R.drawable.pair_airpods3_right),
        listOf("A3053", "A3050", "A3054") to Spec(R.drawable.pair_airpods4, "pair_airpods4", R.drawable.pair_airpods4_case, left = R.drawable.pair_airpods4_left, right = R.drawable.pair_airpods4_right),
        listOf("A3056", "A3055", "A3057") to Spec(R.drawable.pair_airpods4anc, "pair_airpods4anc", R.drawable.pair_airpods4anc_case, left = R.drawable.pair_airpods4anc_left, right = R.drawable.pair_airpods4anc_right),
        listOf("A3531", "A3532", "A3533") to Spec(R.drawable.pair_airpods5, "pair_airpods5", R.drawable.pair_airpods5_case, left = R.drawable.pair_airpods5_left, right = R.drawable.pair_airpods5_right),
        listOf("A3439", "A3440", "A3441") to Spec(R.drawable.pair_airpods5wireless, "pair_airpods5wireless", R.drawable.pair_airpods5wireless_case, left = R.drawable.pair_airpods5wireless_left, right = R.drawable.pair_airpods5wireless_right),
        listOf("A2084", "A2083") to Spec(R.drawable.pair_pro1, "pair_pro1", R.drawable.pair_pro1_case, left = R.drawable.pair_pro1_left, right = R.drawable.pair_pro1_right),
        listOf("A2931", "A2699", "A2698") to Spec(R.drawable.pair_pro2, "pair_pro2", R.drawable.pair_pro2_case, left = R.drawable.pair_pro2_left, right = R.drawable.pair_pro2_right),
        listOf("A3047", "A3048", "A3049") to Spec(R.drawable.pair_pro2, "pair_pro2", R.drawable.pair_pro2_case, left = R.drawable.pair_pro2_left, right = R.drawable.pair_pro2_right),
        listOf("A3063", "A3064", "A3065") to Spec(R.drawable.pair_pro3, "pair_pro3", R.drawable.pair_pro3_case, left = R.drawable.pair_pro3_left, right = R.drawable.pair_pro3_right),
    )
    val byNumber: Map<String, Spec> = entries.filter { it.second.confirmed }.flatMap { (numbers, spec) -> numbers.map { it to spec } }.toMap()
    val byId: Map<Int, Spec> = entries.mapIndexed { index, entry -> index + 1 to entry.second }.toMap()
    fun id(number: String?): Int = if (of(number) == null) 0 else entries.indexOfFirst { number?.trim()?.uppercase() in it.first } + 1
    fun of(number: String?): Spec? = byNumber[number?.trim()?.uppercase()]

    // Native component slots need truthful battery topology even if an old model's official art is unavailable.
    fun singleBattery(number: String?): Boolean = me.hyperpods.bridge.protocol.AirPodsModels.of(number.orEmpty()).singleBattery
    fun hasCaseBattery(number: String?): Boolean = me.hyperpods.bridge.protocol.AirPodsModels.of(number.orEmpty()).hasCaseBattery

    private data class Art(val bitmap: Bitmap, val source: Rect)
    private val cache = object : LruCache<Int, Art>(8 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Art) = value.bitmap.allocationByteCount
    }
    @Volatile private var cachedPackageContext: java.lang.ref.WeakReference<Context>? = null

    private fun resolveModuleContext(host: Context): Context {
        if (host.packageName == BuildConfig.APPLICATION_ID) return host
        cachedPackageContext?.get()?.let { return it }
        return host.createPackageContext(BuildConfig.APPLICATION_ID, 0).also {
            cachedPackageContext = java.lang.ref.WeakReference(it)
        }
    }

    /** Original ProxCard PNGs and decoded animation stills; trim transparent margins only when drawing. */
    fun drawable(host: Context, resource: Int?): Drawable? {
        if (resource == null || resource == R.drawable.hp_enhancement_bluetooth) {
            return resolveModuleContext(host).getDrawable(R.drawable.hp_enhancement_bluetooth)
        }
        val art = synchronized(cache) {
            cache.get(resource) ?: run {
                val context = resolveModuleContext(host)
                // Decode only real bitmaps; XML must go through Android's drawable inflater.
                val type = android.util.TypedValue()
                context.resources.getValue(resource, type, true)
                if (type.string?.endsWith(".xml") == true) return context.getDrawable(resource)
                val bitmap = BitmapFactory.decodeResource(context.resources, resource) ?: return null
                val source = alphaBounds(bitmap)
                Art(bitmap, source).also { cache.put(resource, it) }
            }
        }
        return cropped(art)
    }

    private fun cropped(art: Art): Drawable =
        object : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            override fun draw(canvas: Canvas) { canvas.drawBitmap(art.bitmap, art.source, bounds, paint) }
            override fun getIntrinsicWidth() = art.source.width()
            override fun getIntrinsicHeight() = art.source.height()
            override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
            override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
            @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.TRANSLUCENT
        }

    private fun alphaBounds(bitmap: Bitmap): Rect {
        if (!bitmap.hasAlpha()) return Rect(0, 0, bitmap.width, bitmap.height)
        var left = bitmap.width; var top = bitmap.height; var right = 0; var bottom = 0
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in row.indices) if ((row[x] ushr 24) > 8) {
                left = minOf(left, x); top = minOf(top, y)
                right = maxOf(right, x + 1); bottom = maxOf(bottom, y + 1)
            }
        }
        return if (right > left && bottom > top) Rect(left, top, right, bottom)
            else Rect(0, 0, bitmap.width, bitmap.height)
    }

    /** Bounded RemoteViews bitmap, using the same crop/fit as App and injected ImageViews. */
    fun bitmap(context: Context, resource: Int?, size: Int): Bitmap {
        val picture = drawable(context, resource) ?: error("Apple artwork is missing")
        return fit(picture, size)
    }

    /** Resolve and decode in one resource table, bypassing the process's ID-keyed cache. */
    fun notificationProduct(resources: Resources, number: String?, size: Int): Bitmap? {
        val name = of(number)?.productName ?: return null
        val id = resources.getIdentifier(name, "drawable", BuildConfig.APPLICATION_ID)
        if (id == 0) return null
        val bitmap = BitmapFactory.decodeResource(resources, id) ?: return null
        return fit(cropped(Art(bitmap, alphaBounds(bitmap))), size)
    }

    private fun fit(picture: Drawable, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val scale = minOf(size * .9f / picture.intrinsicWidth, size * .9f / picture.intrinsicHeight)
        val width = (picture.intrinsicWidth * scale).toInt()
        val height = (picture.intrinsicHeight * scale).toInt()
        picture.setBounds((size - width) / 2, (size - height) / 2, (size + width) / 2, (size + height) / 2)
        picture.draw(Canvas(bitmap))
        return bitmap
    }

    /** Package the same fit-centred product view for the launcher's MAML image engine. */
    fun widgetImages(context: Context): Map<String, ByteArray> {
        val images = LinkedHashMap<String, ByteArray>()
        for ((id, spec) in byId) for ((kind, resource) in listOf("device" to spec.product, "left" to spec.left, "right" to spec.right, "case" to (spec.case ?: spec.product))) {
            val picture = drawable(context, resource) ?: error("Apple artwork $id/$kind is missing")
            val bitmap = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
            try {
                val scale = minOf(144f / picture.intrinsicWidth, 144f / picture.intrinsicHeight)
                val width = (picture.intrinsicWidth * scale).toInt()
                val height = (picture.intrinsicHeight * scale).toInt()
                picture.setBounds((160 - width) / 2, (160 - height) / 2, (160 + width) / 2, (160 + height) / 2)
                picture.draw(Canvas(bitmap))
                val bytes = java.io.ByteArrayOutputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)); out.toByteArray()
                }
                for (type in listOf(3, 5)) images["assets/hp${kind}_${id}_$type.png"] = bytes
            } finally { bitmap.recycle() }
        }
        return images
    }
}
