package me.hyperpods.bridge.ui

import java.io.File
import org.json.JSONArray

internal fun visualBaselineHeight(root: File,id: String): Int? {
    val file=File(root,"before/$id.png")
    if(!file.isFile) return null
    val options=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
    android.graphics.BitmapFactory.decodeFile(file.path,options)
    return options.outHeight.takeIf { it>0 }
}

/** Replay every frozen scroll anchor, then add any new tail needed to retain all changed content. */
internal fun visualScrollAnchors(root: File, id: String, end: Int, viewport: Int, phase: String): List<Pair<String,Int>> {
    val result=mutableListOf<Pair<String,Int>>()
    if(phase=="after") {
        val manifest=JSONArray(File(root,"manifest-before.json").readText())
        val entries=(0 until manifest.length()).map { manifest.getJSONObject(it) }
            .filter { it.getString("id").startsWith("$id-part") && !it.isNull("before") }
            .sortedBy { it.getString("id").substringAfterLast("part").toInt() }
        for(entry in entries) {
            val y=Regex("scroll=(\\d+)").find(entry.getString("state"))?.groupValues?.get(1)?.toInt()?:0
            result += entry.getString("id") to y.coerceIn(0,end)
        }
    }
    var y=result.lastOrNull()?.second?:0
    var n=(result.lastOrNull()?.first?.substringAfterLast("part")?.toInt()?:1)+1
    val step=(viewport-120).coerceAtLeast(200)
    while(y<end) { y=(y+step).coerceAtMost(end);result += "$id-part${n.toString().padStart(2,'0')}" to y;n++ }
    return result
}
