package me.hyperpods.bridge.xposed

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class HostViewRestoreTest {
    @Test fun restorationLeavesAdapterManagedChildOrderWithTheHost() {
        val ctx = RuntimeEnvironment.getApplication()
        val ids = mutableListOf(10L, 20L, 30L)
        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            init { setHasStableIds(true) }
            override fun getItemCount() = ids.size
            override fun getItemId(position: Int) = ids[position]
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                object : RecyclerView.ViewHolder(TextView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(200, 80)
                }) {}
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                (holder.itemView as TextView).text = ids[position].toString()
            }
        }
        val recycler = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            itemAnimator = null
            this.adapter = adapter
        }
        val root = FrameLayout(ctx).apply { addView(recycler) }
        fun layout() {
            root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 400, 600)
        }
        fun children() = (0 until recycler.childCount).map { recycler.getChildAt(it) }
        fun holders() = children().map { recycler.getChildViewHolder(it) }
        layout()
        assertEquals(listOf(10L, 20L, 30L), holders().map { it.itemId })
        HostViewRestore.capture(root)
        ids.add(ids.removeAt(0))
        adapter.notifyItemMoved(0, 2)
        layout()
        assertEquals(listOf(20L, 30L, 10L), holders().map { it.itemId })
        assertEquals(listOf(0, 1, 2), holders().map { it.adapterPosition })
        val currentChildren = children()
        HostViewRestore.restore(root)
        assertEquals(currentChildren, children())
        assertEquals(listOf(20L, 30L, 10L), holders().map { it.itemId })
        assertEquals(listOf(0, 1, 2), holders().map { it.adapterPosition })
        layout()
        recycler.adapter = null
        assertEquals(0, recycler.childCount)
    }

    @Test fun restoredRecyclerCanReleaseItsAdapterAndKeepsTheBoundHolder() {
        val ctx = RuntimeEnvironment.getApplication()
        val recycler = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = 3
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                    object : RecyclerView.ViewHolder(TextView(parent.context).apply {
                        layoutParams = RecyclerView.LayoutParams(200, 80)
                    }) {}
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    (holder.itemView as TextView).text = "Native $position"
                }
            }
        }
        val root = FrameLayout(ctx).apply { addView(recycler) }
        root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 400, 600)
        val child = recycler.getChildAt(0)
        assertNotNull(child)
        val holder = recycler.getChildViewHolder(child)
        val params = child.layoutParams
        HostViewRestore.capture(root)
        child.layoutParams.width = 999
        HostViewRestore.restore(root)
        assertSame(holder, recycler.getChildViewHolder(child))
        assertSame(params, child.layoutParams)
        assertEquals(200, child.layoutParams.width)
        recycler.adapter = null // PreferenceFragmentCompat.onDestroyView performs this cleanup.
        assertEquals(0, recycler.childCount)
    }

    private class HostParams(width: Int, height: Int, val holder: Any) :
        LinearLayout.LayoutParams(width, height)

    @Test fun restorationKeepsUnknownSubclassAndItsCurrentHostBookkeeping() {
        val ctx = RuntimeEnvironment.getApplication()
        val child = TextView(ctx)
        val original = HostParams(120, 40, Any()).apply {
            weight = 2f; gravity = 17; setMargins(1, 2, 3, 4)
        }
        val root = LinearLayout(ctx).apply { addView(child, original) }
        HostViewRestore.capture(root)
        // A host rebind may replace its parameter object and holder metadata while we own the card.
        val rebound = HostParams(999, 200, Any()).apply { weight = 9f; gravity = 80 }
        child.layoutParams = rebound
        HostViewRestore.restore(root)
        assertSame(rebound, child.layoutParams)
        assertEquals(120, rebound.width); assertEquals(40, rebound.height)
        assertEquals(2f, rebound.weight); assertEquals(17, rebound.gravity)
        assertEquals(listOf(1, 2, 3, 4), listOf(rebound.leftMargin, rebound.topMargin,
            rebound.rightMargin, rebound.bottomMargin))
    }

    @Test fun withdrawalRestoresOriginalRowsOrderTextLayoutAndClickBehavior() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = LinearLayout(ctx)
        var clicks = 0
        val first = TextView(ctx).apply {
            text = "Native"; setPadding(1, 2, 3, 4)
            setOnClickListener { clicks++ }
        }
        val second = TextView(ctx).apply { text = "Other device" }
        root.addView(first, LinearLayout.LayoutParams(120, 40))
        root.addView(second)
        HostViewRestore.capture(root, restoreChildOrder = true)
        first.text = "HyperPods"; first.isEnabled = false; first.visibility = View.GONE
        first.setPadding(9, 9, 9, 9); first.layoutParams.width = 999
        first.setOnClickListener { clicks += 100 }
        first.isActivated = true; second.isClickable = true; second.isLongClickable = true
        root.removeView(second); root.addView(second, 0)
        HostViewRestore.restore(root)
        assertSame(first, root.getChildAt(0)); assertSame(second, root.getChildAt(1))
        assertEquals("Native", first.text.toString()); assertTrue(first.isEnabled)
        assertEquals(View.VISIBLE, first.visibility); assertEquals(120, first.layoutParams.width)
        assertFalse(first.isActivated); assertFalse(second.isClickable); assertFalse(second.isLongClickable)
        assertEquals(listOf(1, 2, 3, 4), listOf(first.paddingLeft, first.paddingTop, first.paddingRight, first.paddingBottom))
        first.performClick(); assertEquals(1, clicks)
        assertEquals("Other device", second.text.toString())
    }
    @Test fun rootOrderOwnershipDoesNotIncludeNestedHostGroups() {
        val ctx = RuntimeEnvironment.getApplication()
        val root = LinearLayout(ctx)
        val nested = LinearLayout(ctx)
        val first = TextView(ctx); val second = TextView(ctx)
        nested.addView(first); nested.addView(second)
        val sibling = TextView(ctx)
        root.addView(nested); root.addView(sibling)
        HostViewRestore.capture(root, restoreChildOrder = true)
        root.removeView(sibling); root.addView(sibling, 0)
        nested.removeView(second); nested.addView(second, 0)
        HostViewRestore.restore(root)
        assertSame(nested, root.getChildAt(0))
        assertSame(second, nested.getChildAt(0))
        assertSame(first, nested.getChildAt(1))
    }
    @Test fun recaptureDuringInjectionCannotReplaceOriginalAndOtherRootIsUntouched() {
        val ctx = RuntimeEnvironment.getApplication()
        val owned = TextView(ctx).apply { text = "Original" }
        val other = TextView(ctx).apply { text = "Unrelated" }
        HostViewRestore.capture(owned)
        owned.text = "Injected"; HostViewRestore.capture(owned)
        HostViewRestore.restore(owned)
        assertEquals("Original", owned.text.toString())
        assertEquals("Unrelated", other.text.toString())
    }
}
