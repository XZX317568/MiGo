package me.hyperpods.bridge.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.appcompat.app.AppCompatDelegate
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import java.io.File

/** Android-rendered regression scenarios, excluded from every delivery build. */
internal class PreviewScenarios(private val activity: UiPreviewActivity) {
    private val handler = Handler(Looper.getMainLooper())
    private val root get() = activity.findViewById<ViewGroup>(R.id.pageContainer)
    private val fixture get() = activity.fixture
    private val results = arrayListOf<String>()
    private var scenario = ""
    private var gestureStart = 0L
    private var gestureTarget: IosAdaptiveStrengthControl? = null
    private var awaitingRecreation = false
    private var oldBatteryRequest = ""
    private fun views(view: View = root): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun slider() = views().filterIsInstance<IosAdaptiveStrengthControl>().first()
    // Preview-only input synthesis follows the actual thumb geometry without
    // restoring a test-only coordinate API to the delivery control.
    private fun strengthX(control: IosAdaptiveStrengthControl, progress: Int): Float =
        IosAdaptiveStrengthControl::class.java.getDeclaredMethod(
            "xForDisplay", Float::class.javaPrimitiveType
        ).apply { isAccessible = true }.invoke(control, progress.toFloat()) as Float
    private fun adaptiveVisible() = views().filterIsInstance<IosAdaptiveStrengthControl>().any { it.isShown }
    private fun checkListeningSection(name: String, visible: Boolean) {
        val header = views().filterIsInstance<TextView>().first {
            it.tag == "hp_header" && it.text == activity.getString(R.string.sec_listening_modes)
        }
        val card = root.findViewById<View>(R.id.segNoise).parent.parent as IosCard
        val expected = if (visible) View.VISIBLE else View.GONE
        check(name, header.visibility == expected && card.visibility == expected)
    }
    private fun checkWrappedSection() {
        val card = IosCard(activity)
        val wrapper = android.widget.LinearLayout(activity)
        val leaf = TextView(activity)
        val header = TextView(activity)
        val footer = TextView(activity)
        wrapper.addView(leaf)
        card.addView(wrapper)
        card.bindSectionText(listOf(header, footer))
        leaf.visibility = View.GONE
        leaf.recomputeContainingCard()
        check("wrapped empty content collapses card header and footer",
            listOf(card, header, footer).all { it.visibility == View.GONE })
        leaf.visibility = View.VISIBLE
        leaf.recomputeContainingCard()
        check("wrapped content restores card header and footer",
            listOf(card, header, footer).all { it.visibility == View.VISIBLE })
    }
    private fun dragEq(graph: IosEqGraph, fraction: Float = .25f, band: Int = 1) {
        val start = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN to .5f, MotionEvent.ACTION_MOVE to fraction,
            MotionEvent.ACTION_UP to fraction).forEach { (action, y) ->
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                graph.width * (.1f + band * .4f), graph.height * y, 0)
            graph.dispatchTouchEvent(event)
            event.recycle()
        }
    }
    private fun eqBands(graph: IosEqGraph): List<Int> =
        (IosEqGraph::class.java.getDeclaredField("bands").apply { isAccessible = true }
            .get(graph) as IntArray).toList()

    private fun checkModeGeometry(expanded: Boolean) {
        val segmented = root.findViewById<IosSegmented>(R.id.segNoise)
        val icons = segmented.getChildAt(0) as ViewGroup
        val labels = segmented.getChildAt(1) as ViewGroup
        val cells = (1 until icons.childCount).map { icons.getChildAt(it) }
        val geometry = "expanded=$expanded widths=${cells.map { it.width }} " +
            "assigned=${cells.map { it.layoutParams.width }}"
        results.add("INFO mode geometry $geometry")
        check("mode labels retain one column per icon", labels.childCount == cells.size)
        cells.forEachIndexed { index, cell ->
            val label = labels.getChildAt(index)
            check("mode $index label aligns with its icon", cell.translationX == label.translationX && cell.width == label.width)
            if (expanded && index == 0 && cells.size == 4) {
                check("Off is collapsed only during adaptive selection",
                    cell.width == 0 && !cell.isClickable && !label.isClickable)
            } else {
                check("mode $index remains clickable", cell.isEnabled && cell.isClickable && label.isClickable)
            }
        }
        if (!expanded) {
            check("unselected adaptive modes are equal width",
                cells.maxOf { it.width } - cells.minOf { it.width } <= cells.size - 1, geometry)
        } else {
            val selected = slider().parent as View
            check("selected adaptive track expands",
                cells.filter { it !== selected && it.width > 0 }.all { selected.width > it.width }, geometry)
        }
    }

    private fun verticalStrengthGesture() {
        val seek = slider()
        val start = SystemClock.uptimeMillis()
        val x = strengthX(seek, seek.progress)
        val slop = android.view.ViewConfiguration.get(activity).scaledTouchSlop
        listOf(MotionEvent.ACTION_DOWN to seek.height / 2f,
            MotionEvent.ACTION_MOVE to seek.height / 2f + slop * 4,
            MotionEvent.ACTION_UP to seek.height / 2f + slop * 4).forEach { (action, y) ->
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            seek.dispatchTouchEvent(event)
            event.recycle()
        }
    }
    private fun check(name: String, condition: Boolean, details: String = "") {
        require(condition) { if (details.isEmpty()) name else "$name: $details" }
        results.add("PASS $name")
    }
    private fun checkScroll(name: String, expected: Int) {
        val scroll = root.findViewById<NestedScrollView>(R.id.pageScroll)
        check(name, scroll.scrollY == expected,
            "expected=$expected actual=${scroll.scrollY} viewport=${scroll.height} " +
                "content=${scroll.getChildAt(0)?.height} pages=${root.childCount}")
    }
    private fun finish(error: Throwable? = null) {
        if (error != null) results.add("FAIL ${error.stackTraceToString()}")
        val output = File(activity.filesDir, "$scenario-results.txt")
        val temporary = File(activity.filesDir, "$scenario-results.tmp")
        temporary.writeText(results.joinToString("\n"))
        require(temporary.renameTo(output)) { "Could not publish completed $scenario results" }
    }
    private fun steps(vararg actions: Pair<Long, () -> Unit>) {
        var delay = 0L
        actions.forEachIndexed { index, (wait, action) ->
            delay += wait
            handler.postDelayed({
                if (results.any { it.startsWith("FAIL") }) return@postDelayed
                try {
                    action()
                    if (index == actions.lastIndex && !awaitingRecreation) finish()
                } catch (error: Throwable) { finish(error) }
            }, delay)
        }
    }
    private fun touch(action: Int, fraction: Float) {
        // A disconnect can remove the slider. The remainder of that gesture still
        // belongs to its original target, not a fresh lookup in the current page.
        val seek = if (action == MotionEvent.ACTION_DOWN) slider().also {
            gestureStart = SystemClock.uptimeMillis()
            gestureTarget = it
        } else requireNotNull(gestureTarget) { "No active preview strength gesture" }
        val event = MotionEvent.obtain(gestureStart, SystemClock.uptimeMillis(), action,
            strengthX(seek, if (action == MotionEvent.ACTION_DOWN) seek.progress else (fraction * 100).toInt()),
            seek.height / 2f, 0)
        seek.dispatchTouchEvent(event)
        event.recycle()
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) gestureTarget = null
    }

    private fun edgeGesture(cancelled: Boolean) {
        val start = SystemClock.uptimeMillis()
        val location = IntArray(2)
        root.getLocationInWindow(location)
        listOf(MotionEvent.ACTION_DOWN to 1f,
            MotionEvent.ACTION_MOVE to root.width * .7f,
            (if (cancelled) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP) to root.width * .7f)
            .forEach { (action, x) ->
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                    location[0] + x, location[1] + root.height / 3f, 0)
                activity.dispatchTouchEvent(event)
                event.recycle()
            }
    }

    fun run(name: String, restored: Boolean) {
        scenario = name
        when (name) {
            "state" -> state()
            "navigation" -> navigation(restored)
            "wide" -> wide()
            "layout" -> layout()
            "theme" -> theme(restored)
            "battery" -> battery()
            "listening_options" -> listeningOptions(restored)
            "strength_feedback" -> strengthFeedback()
            "strength_live" -> strengthLive()
            "page_transition" -> pageTransition(restored)
            "navigation_icons" -> navigationIcons()
            "hearing_entries" -> hearingEntries(restored)
        }
    }

    private fun hearingEntries(restored: Boolean) {
        // Model changes can trigger a full layout. Give each navigation its own
        // animation interval instead of spending it on earlier queued layout work.
        fun afterEach(vararg actions: Pair<Long, () -> Unit>) {
            fun next(index: Int) {
                val (wait, action) = actions[index]
                handler.postDelayed({
                    try {
                        action()
                        if (index < actions.lastIndex) next(index + 1)
                        else if (!awaitingRecreation) finish()
                    } catch (error: Throwable) { finish(error) }
                }, wait)
            }
            next(0)
        }
        fun row(title: Int) = views().filterIsInstance<IosRow>().first {
            it.titleText() == activity.getString(title)
        }
        fun title() = activity.findViewById<TextView>(R.id.tvNavTitle).text.toString()
        fun noWrites() = fixture.strengthWrites == 0 && fixture.modeWrites == 0 &&
            fixture.toggleWrites == 0
        // 2026-10-15：听力健康段收进无障碍页 → 这一组检查改在 page_a11y 上做
        // （主页不再有这段，所以调用前必须先 openPage("a11y")）。
        fun a11yHearing(visible: Boolean, protection: Boolean) {
            check("hearing protection entry follows its control capability",
                row(R.string.row_ppe).visibility == if (protection) View.VISIBLE else View.GONE)
            check("hearing aid entry follows its control capability",
                row(R.string.row_hearing_aid).visibility == if (visible) View.VISIBLE else View.GONE)
            val expected = if (visible) View.VISIBLE else View.GONE
            check("hearing card and its footer follow visible entries",
                (row(R.string.row_ppe).parent as View).visibility == expected &&
                    views().filterIsInstance<TextView>().filter {
                        it.text == activity.getString(R.string.footer_hearing_health)
                    }.all { it.visibility == expected })
        }
        fun scrollToHearing() {
            val scroll = root.findViewById<NestedScrollView>(R.id.pageScroll)
            val rect = android.graphics.Rect()
            val target = row(R.string.row_hearing_aid)
            target.getDrawingRect(rect)
            scroll.offsetDescendantRectToMyCoords(target, rect)
            scroll.scrollTo(0, rect.top - scroll.height / 3)
        }
        fun capture(name: String) {
            val bitmap = android.graphics.Bitmap.createBitmap(root.width, root.height,
                android.graphics.Bitmap.Config.ARGB_8888)
            root.draw(android.graphics.Canvas(bitmap))
            File(activity.filesDir, "hearing_entries-$name.png").outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
        // 2026-10-15：听力健康段收进无障碍页，导航层级由「主页 → hha/hpp」变成
        // 「主页 → 无障碍 → hha/hpp」，所以返回的目标页与下面这些断言同步改成无障碍页。
        fun onA11y() = title() == activity.getString(R.string.sec_a11y)
        fun homeHasNoHearingRows() = views().filterIsInstance<IosRow>().none {
            it.titleText() == activity.getString(R.string.row_hearing_aid) ||
                it.titleText() == activity.getString(R.string.row_ppe)
        }
        if (restored) {
            try {
                results.addAll(File(activity.filesDir, "hearing-before-recreate.txt").readLines())
                afterEach(
                    0L to {
                        check("unsupported restored hearing page returns to a usable home",
                            title() == fixture.name && root.childCount == 1 &&
                                root.getChildAt(0).translationX == 0f)
                        check("home no longer carries the hearing rows (they moved to a11y)",
                            homeHasNoHearingRows())
                        activity.openPage("a11y")
                    },
                    100L to {
                        check("restored hearing rows live on the accessibility page", onA11y())
                        a11yHearing(visible = true, protection = false)
                        scrollToHearing()
                    },
                    100L to {
                        capture("pro2-a11y")
                        check("restored hearing navigation never writes device settings", noWrites())
                    }
                )
            } catch (error: Throwable) { finish(error) }
            return
        }
        afterEach(
            0L to {
                fixture.model = "A3049"
                HpControlBus.notifyChanged()
                check("home no longer carries the hearing rows (they moved to a11y)",
                    homeHasNoHearingRows())
                activity.openPage("a11y")
                check("accessibility page opens for the hearing rows", onA11y())
                a11yHearing(visible = true, protection = false)
                activity.openPage("hpp")
                check("direct unsupported protection route does not open an empty page",
                    onA11y() && root.childCount == 1)
                row(R.string.row_hearing_aid).performClick()
            },
            400L to {
                check("Pro 2 hearing aid entry still opens its actual control",
                    title() == activity.getString(R.string.row_hearing_aid) &&
                        row(R.string.row_hearing_aid_switch).isShown &&
                        views().filterIsInstance<IosSwitch>().single().isEnabled)
                activity.onBackPressedDispatcher.onBackPressed()
            },
            400L to {
                check("hearing aid returns to the accessibility page",
                    onA11y() && root.childCount == 1 && row(R.string.row_hearing_aid).isShown)
                check("the same pages still gate the protection entry",
                    row(R.string.row_ppe).visibility == View.GONE)
                activity.onBackPressedDispatcher.onBackPressed()
            },
            400L to {
                check("accessibility page returns to home before the model changes",
                    title() == fixture.name && root.childCount == 1)
                activity.openPage("a11y")
                for (model in listOf("A2084", "", "unknown-model")) {
                    fixture.model = model
                    HpControlBus.notifyChanged()
                    a11yHearing(visible = false, protection = false)
                }
                fixture.model = "A3063"
                HpControlBus.notifyChanged()
                a11yHearing(visible = true, protection = true)
                row(R.string.row_ppe).performClick()
            },
            400L to {
                check("Pro 3 protection page contains the enabled PPE control",
                    title() == activity.getString(R.string.row_ppe) &&
                        row(R.string.row_ppe).isShown &&
                        views().filterIsInstance<IosSwitch>().single().isEnabled,
                    "title=${title()} pages=${root.childCount} model=${fixture.model}")
                capture("pro3-protection")
                fixture.connected = false
                fixture.notifyChanged()
            },
            200L to {
                check("temporary disconnect preserves the existing hearing route",
                    title() == activity.getString(R.string.row_ppe))
                fixture.connected = true
                fixture.notifyChanged()
            },
            250L to {
                check("same-model reconnect restores the hearing control without navigating",
                    title() == activity.getString(R.string.row_ppe) && row(R.string.row_ppe).isShown)
                fixture.model = "A3049"
                fixture.notifyChanged()
            },
            250L to {
                check("actual model change leaves the unavailable page without old layers",
                    onA11y() && root.childCount == 1 &&
                        root.getChildAt(0).translationX == 0f)
                fixture.model = "A3063"
                HpControlBus.notifyChanged()
                row(R.string.row_ppe).performClick()
            },
            400L to {
                check("hearing navigation never changes headset settings", noWrites())
                File(activity.filesDir, "hearing-before-recreate.txt").writeText(results.joinToString("\n"))
                // Save an open Pro 3 route, then restore against the actual Pro 2 fixture.
                activity.intent.putExtra("model", "A3049")
                awaitingRecreation = true
                activity.recreate()
            }
        )
    }

    private fun navigationIcons() = steps(
        0L to {
            val labels = listOf(R.string.row_audio_routing, R.string.row_controls_gestures,
                R.string.sec_a11y, R.string.sec_battery, R.string.sec_find)
                .map { activity.getString(it) }
            val rows = views().filterIsInstance<IosRow>().filter { it.titleText() in labels }
            check("all five category entrances are present", rows.size == 5)
            val size = activity.resources.getDimensionPixelSize(R.dimen.hp_nav_icon_size)
            val icons = rows.map { it.getChildAt(0) as android.widget.ImageView }
            check("category icons share one size and leading alignment",
                icons.all { it.width == size && it.height == size && it.left == icons.first().left })
            rows.zip(icons).forEach { (row, icon) ->
                check("${row.titleText()} icon and chevron are vertically centred",
                    listOf(icon, row.getChildAt(row.childCount - 1)).all {
                        kotlin.math.abs(it.top + it.height / 2f - row.height / 2f) <= 1f
                    })
                check("${row.titleText()} retains an untransformed navigation target",
                    row.isClickable && row.isEnabled && row.rotation == 0f &&
                        icon.rotation == 0f && icon.scaleX == 1f && icon.scaleY == 1f)
            }

            val strip = android.graphics.Bitmap.createBitmap(size * icons.size, size,
                android.graphics.Bitmap.Config.ARGB_8888)
            val stripCanvas = android.graphics.Canvas(strip)
            icons.forEachIndexed { index, icon ->
                val bitmap = android.graphics.Bitmap.createBitmap(size, size,
                    android.graphics.Bitmap.Config.ARGB_8888)
                icon.draw(android.graphics.Canvas(bitmap))
                stripCanvas.drawBitmap(bitmap, (index * size).toFloat(), 0f, null)
                if (index <= 1) {
                    fun white(x: Int, y: Int): Boolean {
                        val color = bitmap.getPixel(x, y)
                        return android.graphics.Color.alpha(color) > 240 &&
                            android.graphics.Color.red(color) > 240 &&
                            android.graphics.Color.green(color) > 240 &&
                            android.graphics.Color.blue(color) > 240
                    }
                    val pixels = (0 until size).flatMap { y ->
                        (0 until size).filter { x -> white(x, y) }.map { x -> x to y }
                    }
                    check("${labels[index]} has a visible white glyph", pixels.size > size)
                    val cx = (pixels.minOf { it.first } + pixels.maxOf { it.first } + 1) / 2f
                    val cy = (pixels.minOf { it.second } + pixels.maxOf { it.second } + 1) / 2f
                    val tolerance = activity.resources.displayMetrics.density * .7f
                    check("${labels[index]} glyph is centred within its badge",
                        kotlin.math.abs(cx - size / 2f) <= tolerance &&
                            kotlin.math.abs(cy - size / 2f) <= tolerance,
                        "size=$size centre=($cx,$cy)")
                    if (index == 1) {
                        val fingerCentres = listOf(9.8f, 10.6f).map { y ->
                            val xs = (0 until size).filter { x -> white(x, (y / 29f * size).toInt()) }
                            check("upright finger is visible at y=$y", xs.isNotEmpty())
                            (xs.first() + xs.last() + 1) / 2f
                        }
                        check("gesture finger is vertical on the badge centre line",
                            fingerCentres.all { kotlin.math.abs(it - size / 2f) <= 1f })
                    }
                }
                bitmap.recycle()
            }
            File(activity.filesDir, "navigation_icons.png").outputStream().use {
                strip.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            strip.recycle()

            val scroll = root.findViewById<NestedScrollView>(R.id.pageScroll)
            val rect = android.graphics.Rect()
            rows.first().getDrawingRect(rect)
            scroll.offsetDescendantRectToMyCoords(rows.first(), rect)
            scroll.scrollTo(0, rect.top - activity.resources.getDimensionPixelSize(R.dimen.hp_page_margin))
        },
        150L to {
            check("category icon inspection never writes headset settings",
                fixture.strengthWrites == 0 && fixture.modeWrites == 0 && fixture.toggleWrites == 0)
        }
    )

    private fun listeningOptions(restored: Boolean) {
        fun cells(): List<View> {
            val icons = root.findViewById<IosSegmented>(R.id.segNoise).getChildAt(0) as ViewGroup
            return (1 until icons.childCount).map { icons.getChildAt(it) }
        }
        steps(0L to {
            check("four listening modes remain after recreation=$restored", cells().size == 4)
            check("fixed order is off transparency adaptive cancellation",
                cells().map { it.contentDescription.toString() } ==
                    listOf(R.string.mode_off, R.string.mode_transparency, R.string.mode_adaptive, R.string.mode_anc)
                        .map(activity::getString))
            checkModeGeometry(expanded = fixture.mode == NoiseMode.ADAPTIVE)
            check("layout never writes headset settings",
                fixture.modeWrites == 0 && fixture.toggleWrites == 0 && fixture.strengthWrites == 0)
            if (!restored) { awaitingRecreation = true; activity.recreate() }
        })
    }

    private fun strengthFeedback() = steps(
        0L to {
            fixture.mode = NoiseMode.ADAPTIVE
            HpControlBus.notifyChanged()
            check("initial strength comes through correlated App state",
                HpControlBus.displayedAdaptiveStrength().reported == 50 && slider().progress == 50)
            fixture.confirmStrength = false
            check("one strength edit is accepted", HpControlBus.selectAdaptiveStrength(70) == 0)
            check("local acceptance is not a physical report",
                fixture.strength == 70 && fixture.reportedStrength == 50 &&
                    HpControlBus.displayedAdaptiveStrength().phase == AdaptiveStrengthFeedback.Phase.PENDING)
            // 2026-10-15：用户要求去掉那行「正在确认强度…」小字。文案资源已删除 —— 界面里已没有
            // 任何引用它的地方（再引用就编译不过），所以这里只需要钉住"值跟着手指走"。
            check("provisional target is visible", slider().progress == 70)
            activity.sendPreviewBattery()
        },
        250L to {
            check("repeated old snapshot cannot confirm the target",
                HpControlBus.displayedAdaptiveStrength().phase == AdaptiveStrengthFeedback.Phase.PENDING)
            check("refresh does not repeat a strength command", fixture.strengthWrites == 1)
        },
        (AdaptiveStrengthFeedback.CONFIRM_MS + 100L) to {
            // 2026-10-15：耳机不为每次写入回报 0x2E，旧口径"超时退回旧值 + 一行耳机未确认"实测
            // 表现为拖完等 6 秒还弹回原处。现在改成保留用户选的值，且不再显示任何提示文字。
            check("silent timeout keeps the submitted strength", slider().progress == 70)
            check("no status line is shown for strength",
                HpControlBus.displayedAdaptiveStrength().phase == AdaptiveStrengthFeedback.Phase.REPORTED)
            check("timeout neither retries strength nor switches mode",
                fixture.strengthWrites == 1 && fixture.modeWrites == 0)
            fixture.reportStrength(70)
            check("late physical report keeps the same value and is reported",
                slider().progress == 70 &&
                    HpControlBus.displayedAdaptiveStrength().phase == AdaptiveStrengthFeedback.Phase.REPORTED)
            HpControlBus.selectAdaptiveStrength(80)
            fixture.batterySession++
            fixture.batterySequence++
            fixture.reportedStrength = 30
            fixture.strength = 30
            fixture.strengthSequence++
            fixture.strengthObservedAt = SystemClock.elapsedRealtime()
            activity.sendPreviewBattery()
        },
        350L to {
            check("physical reconnect cancels the earlier provisional strength",
                slider().progress == 30 &&
                    HpControlBus.displayedAdaptiveStrength().phase == AdaptiveStrengthFeedback.Phase.REPORTED)
            check("reconnect never replays a strength command", fixture.strengthWrites == 2)
            activity.sendPreviewBattery(session = fixture.batterySession - 1)
        },
        200L to {
            check("old-session state cannot replace the current report", slider().progress == 30)
            fixture.failWrite = true
            check("transport rejection preserves physical strength",
                HpControlBus.selectAdaptiveStrength(60) != 0 && slider().progress == 30 &&
                    HpControlBus.displayedAdaptiveStrength().phase == AdaptiveStrengthFeedback.Phase.REPORTED)
            fixture.failWrite = false
            fixture.confirmStrength = true
            check("fresh matching report confirms exactly one write",
                HpControlBus.selectAdaptiveStrength(50) == 0 &&
                    HpControlBus.displayedAdaptiveStrength().phase == AdaptiveStrengthFeedback.Phase.REPORTED &&
                    slider().progress == 50 && fixture.strengthWrites == 3)
            fixture.confirmStrength = false
            HpControlBus.selectAdaptiveStrength(70)
        },
        (AdaptiveStrengthFeedback.CONFIRM_MS + 100L) to {
            check("final render keeps the submitted strength instead of reverting",
                slider().progress == 70 &&
                    HpControlBus.displayedAdaptiveStrength().phase == AdaptiveStrengthFeedback.Phase.REPORTED)
            check("no automatic retry after multiple feedback paths", fixture.strengthWrites == 4 &&
                fixture.modeWrites == 0 && fixture.toggleWrites == 0)
        }
    )

    private fun strengthLive() = steps(
        0L to {
            fixture.mode = NoiseMode.ADAPTIVE
            HpControlBus.notifyChanged()
            touch(MotionEvent.ACTION_DOWN, .5f)
            touch(MotionEvent.ACTION_MOVE, .6f)
            check("first movement writes while the finger is down",
                fixture.strengthSamples.map { it.second } == listOf(60))
            touch(MotionEvent.ACTION_MOVE, .7f)
            touch(MotionEvent.ACTION_MOVE, .8f)
            check("thumb follows every movement without waiting for Bluetooth", slider().progress == 80)
            check("rapid movements coalesce rather than queue", fixture.strengthWrites == 1)
        },
        140L to {
            check("held finger sends the latest value at the sampling deadline",
                fixture.strengthSamples.map { it.second } == listOf(60, 80))
            check("live writes are spaced instead of flooding the transport",
                fixture.strengthSamples[1].first - fixture.strengthSamples[0].first >= AdaptiveStrengthGesture.SAMPLE_MS)
            touch(MotionEvent.ACTION_MOVE, .9f)
            touch(MotionEvent.ACTION_UP, .9f)
            check("release flushes the exact final value immediately",
                fixture.strengthSamples.map { it.second } == listOf(60, 80, 90) && slider().progress == 90)
        },
        180L to {
            check("release leaves no delayed duplicate", fixture.strengthWrites == 3)
            touch(MotionEvent.ACTION_DOWN, .9f)
            touch(MotionEvent.ACTION_MOVE, .4f)
            touch(MotionEvent.ACTION_MOVE, .2f)
            touch(MotionEvent.ACTION_CANCEL, .2f)
            check("cancel drops only the unsent latest value",
                fixture.strengthSamples.map { it.second } == listOf(60, 80, 90, 40))
        },
        180L to {
            check("cancelled drag has no trailing or compensating write",
                fixture.strengthWrites == 4 && slider().progress == 40)
            touch(MotionEvent.ACTION_DOWN, .4f)
            touch(MotionEvent.ACTION_MOVE, .6f)
            touch(MotionEvent.ACTION_MOVE, .8f)
            HpControlBus.invalidateSession()
            HpControlBus.notifyChanged()
            touch(MotionEvent.ACTION_UP, .8f)
        },
        180L to {
            check("session replacement drops queued samples and release",
                fixture.strengthWrites == 5 && fixture.strengthSamples.last().second == 60)
            fixture.reportStrength(50)
            fixture.failWrite = true
            touch(MotionEvent.ACTION_DOWN, .5f)
            touch(MotionEvent.ACTION_MOVE, .7f)
            touch(MotionEvent.ACTION_MOVE, .9f)
            touch(MotionEvent.ACTION_UP, .9f)
        },
        180L to {
            check("transport failure stops the drag without retry",
                fixture.strengthAttempts == 6 && fixture.strengthWrites == 5 && slider().progress == 50)
            fixture.failWrite = false
            check("live strength never changes listening mode or shared toggles",
                fixture.modeWrites == 0 && fixture.toggleWrites == 0)
            results.add("INFO live samples ${fixture.strengthSamples}")
        }
    )

    private fun state() = steps(
        0L to {
            checkWrappedSection()
            fixture.mode = NoiseMode.TRANSPARENCY
            HpControlBus.notifyChanged()
            checkListeningSection("supported listening section is visible", true)
            check("adaptive initially collapsed", !adaptiveVisible())
            checkModeGeometry(expanded = false)
            HpControlBus.selectNoiseMode(NoiseMode.ADAPTIVE)
        },
        400L to {
            check("adaptive strength is inside selected icon", adaptiveVisible())
            check("strength control is inside the selected capsule", slider().parent is android.widget.FrameLayout &&
                (slider().parent as View).isSelected)
            checkModeGeometry(expanded = true)
            val originalWrites = fixture.strengthWrites
            HpControlBus.notifyChanged()
            check("programmatic refresh does not write", fixture.strengthWrites == originalWrites)
            touch(MotionEvent.ACTION_DOWN, .3f)
            touch(MotionEvent.ACTION_MOVE, .7f)
        },
        450L to {
            check("drag writes while the finger is down", fixture.strengthWrites == 1 && fixture.strength in 68..72)
            val held = slider().progress
            fixture.reportStrength(15)
            HpControlBus.notifyChanged()
            check("device refresh keeps finger control", slider().progress == held)
            touch(MotionEvent.ACTION_UP, .7f)
            check("unchanged release does not repeat its live sample", fixture.strengthWrites == 1)
            check("strength drag never reselects listening mode", fixture.modeWrites == 1)
            touch(MotionEvent.ACTION_DOWN, .4f)
            touch(MotionEvent.ACTION_MOVE, .8f)
            val writesBeforeReconnect = fixture.strengthWrites
            HpControlBus.invalidateSession()
            HpControlBus.notifyChanged()
            touch(MotionEvent.ACTION_UP, .8f)
            check("reconnect cancels remaining old-gesture writes", fixture.strengthWrites == writesBeforeReconnect)
            touch(MotionEvent.ACTION_DOWN, .3f)
            touch(MotionEvent.ACTION_MOVE, .2f)
            val writesBeforeCancel = fixture.strengthWrites
            touch(MotionEvent.ACTION_CANCEL, .2f)
            check("cancel does not add a write", fixture.strengthWrites == writesBeforeCancel)
            fixture.failWrite = true
            HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION)
            check("failed mode retains adaptive and slider", HpControlBus.displayedNoiseMode() == NoiseMode.ADAPTIVE &&
                adaptiveVisible())
            val attemptsBeforeFailure = fixture.strengthAttempts
            touch(MotionEvent.ACTION_DOWN, .4f)
            touch(MotionEvent.ACTION_MOVE, .4f)
            touch(MotionEvent.ACTION_UP, .4f)
            check("failed strength restores value", slider().progress == fixture.strength &&
                fixture.strengthAttempts == attemptsBeforeFailure + 1 &&
                fixture.strengthWrites == writesBeforeCancel)
            fixture.failWrite = false
            touch(MotionEvent.ACTION_DOWN, .7f)
            touch(MotionEvent.ACTION_MOVE, .9f)
            val writesBeforeAccessibility = fixture.strengthWrites
            val arguments = android.os.Bundle().apply {
                putFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 65f)
            }
            check("accessibility sets adaptive strength", slider().performAccessibilityAction(
                android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, arguments) &&
                fixture.strength == 65 && fixture.strengthWrites == writesBeforeAccessibility + 1)
            touch(MotionEvent.ACTION_UP, .9f)
            check("accessibility edit cancels an older finger gesture",
                fixture.strength == 65 && fixture.strengthWrites == writesBeforeAccessibility + 1)
            slider().onKeyDown(android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_LEFT))
            check("keyboard adjusts adaptive strength",
                fixture.strength == 60 && fixture.strengthWrites == writesBeforeAccessibility + 2)
            val boundaryAttempts = fixture.strengthAttempts
            fixture.reportStrength(0)
            HpControlBus.notifyChanged()
            slider().onKeyDown(android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_LEFT))
            fixture.reportStrength(100)
            HpControlBus.notifyChanged()
            slider().onKeyDown(android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
                android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT))
            val unchanged = android.os.Bundle().apply {
                putFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 100f)
            }
            slider().performAccessibilityAction(
                android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, unchanged)
            check("endpoint keyboard and same-value accessibility never write",
                fixture.strengthAttempts == boundaryAttempts)
            verticalStrengthGesture()
            check("vertical strength gesture never writes", fixture.strengthAttempts == boundaryAttempts)
            fixture.reportStrength(60)
            HpControlBus.notifyChanged()
            val writesBeforeTap = fixture.strengthWrites
            touch(MotionEvent.ACTION_DOWN, .6f)
            touch(MotionEvent.ACTION_UP, .6f)
            check("tapping selected icon does not write", fixture.strengthWrites == writesBeforeTap && fixture.modeWrites == 1)
            touch(MotionEvent.ACTION_DOWN, .6f)
            touch(MotionEvent.ACTION_MOVE, .8f)
            val writesBeforeModeChange = fixture.strengthWrites
            fixture.confirmMode = false
            HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION)
            check("pending selection collapses slider", !adaptiveVisible())
            touch(MotionEvent.ACTION_UP, .8f)
            check("switching modes cancels remaining strength samples",
                fixture.strengthWrites == writesBeforeModeChange)
            fixture.status = me.hyperpods.bridge.ListeningModePresentation.SEND_FAILED_STATUS
            HpControlBus.notifyChanged()
            check("async send failure restores selector and slider", HpControlBus.displayedNoiseMode() == NoiseMode.ADAPTIVE &&
                adaptiveVisible())
            check("async mode failure has one consumable message",
                HpControlBus.takeModeFailure() == ModeRequestFeedback.Failure.SEND_FAILED)
            HpControlBus.notifyChanged()
            check("duplicate mode failure does not repeat message", HpControlBus.takeModeFailure() == null)
            HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION)
            check("new request clears prior failure", HpControlBus.displayedNoiseMode() == NoiseMode.NOISE_CANCELLATION &&
                !adaptiveVisible())
        },
        (me.hyperpods.bridge.ListeningModePresentation.GRACE_MS + 400L) to {
            check("mode timeout restores selector and slider", HpControlBus.displayedNoiseMode() == NoiseMode.ADAPTIVE &&
                adaptiveVisible())
            fixture.confirmMode = true
            listOf(1, 3, 2, 3, 1, 2).forEach { HpControlBus.selectNoiseMode(it) }
            check("rapid modes settle together", HpControlBus.displayedNoiseMode() == 2 &&
                !adaptiveVisible())
            fixture.mode = 3
            HpControlBus.notifyChanged()
            check("external mode expands adaptive", adaptiveVisible())
            touch(MotionEvent.ACTION_DOWN, .5f)
            touch(MotionEvent.ACTION_MOVE, .9f)
            val attemptsBeforeDisconnect = fixture.strengthAttempts
            fixture.connected = false
            HpControlBus.invalidateSession()
            HpControlBus.notifyChanged()
            touch(MotionEvent.ACTION_UP, .9f)
            check("disconnect during strength drag stops further submissions",
                fixture.strengthAttempts == attemptsBeforeDisconnect)
            check("disconnect clears mode and slider", HpControlBus.displayedNoiseMode() == null &&
                !adaptiveVisible())
            checkListeningSection("disconnect collapses listening card and header", false)
            fixture.connected = true
            HpControlBus.notifyChanged()
            checkListeningSection("reconnect restores listening card and header", true)
            fixture.model = "UNKNOWN"
            HpControlBus.notifyChanged()
            checkListeningSection("unknown model collapses listening card and header", false)
            fixture.model = "A2084"
            fixture.mode = NoiseMode.TRANSPARENCY
            HpControlBus.notifyChanged()
            checkListeningSection("non-adaptive model retains listening section", true)
            check("non-adaptive model has no strength control", !adaptiveVisible())
            fixture.model = "A3063"
            HpControlBus.notifyChanged()
            checkListeningSection("known model restores listening section", true)
            activity.openPage("eq")
        },
        500L to {
            val graph = root.findViewById<IosEqGraph>(R.id.eqGraph)
            check("recommended EQ is disabled", !graph.graphEnabled && graph.alpha == .35f)
            dragEq(graph)
            check("recommended EQ gesture does not write", fixture.eqWrites == 0)
            root.findViewById<IosOptionRow>(R.id.eqOptCustom).performClick()
            check("custom EQ enables graph and selection", fixture.customEq && graph.graphEnabled &&
                graph.alpha == 1f && root.findViewById<IosOptionRow>(R.id.eqOptCustom).isSelected)
            dragEq(graph)
            check("custom EQ drag writes changed band", fixture.eqWrites > 0 && fixture.eqMid > 50 &&
                fixture.eqLow == 50 && fixture.eqHigh == 50)
            root.findViewById<IosOptionRow>(R.id.eqOptRecommended).performClick()
            val writes = fixture.eqWrites
            dragEq(graph)
            check("recommended selection disables graph again", !fixture.customEq &&
                !graph.graphEnabled && fixture.eqWrites == writes &&
                root.findViewById<IosOptionRow>(R.id.eqOptRecommended).isSelected)
            root.findViewById<IosOptionRow>(R.id.eqOptCustom).performClick()
            val before = eqBands(graph)
            fixture.failEqWrite = true
            dragEq(graph, .75f)
            check("failed optimistic EQ write restores the visible curve",
                eqBands(graph) == before && fixture.eqMid != before[1])
            fixture.notifyChanged()
        },
        300L to {
            val graph = root.findViewById<IosEqGraph>(R.id.eqGraph)
            check("failed EQ echo cannot replace the restored curve", eqBands(graph)[1] != fixture.eqMid)
            fixture.failEqWrite = false
            dragEq(graph, .35f, band = 0)
            check("successful EQ edit releases the rejected snapshot",
                eqBands(graph) == listOf(fixture.eqLow, fixture.eqMid, fixture.eqHigh))
            fixture.failEqModeWrite = true
            root.findViewById<IosOptionRow>(R.id.eqOptRecommended).performClick()
            check("failed optimistic mode change keeps custom EQ visible",
                !fixture.customEq && graph.graphEnabled &&
                root.findViewById<IosOptionRow>(R.id.eqOptCustom).isSelected)
            fixture.notifyChanged()
        },
        300L to {
            val graph = root.findViewById<IosEqGraph>(R.id.eqGraph)
            check("failed EQ mode echo retains selection", graph.graphEnabled &&
                root.findViewById<IosOptionRow>(R.id.eqOptCustom).isSelected)
            fixture.failEqModeWrite = false
            root.findViewById<IosOptionRow>(R.id.eqOptRecommended).performClick()
            check("successful EQ mode retry releases rejection", !graph.graphEnabled)
        }
    )

    private fun layout() = steps(
        0L to {
            val width = activity.window.decorView.width
            val position = IntArray(2)
            views().filter { it.isShown && it.width > 0 }.forEach { view ->
                view.getLocationInWindow(position)
                check("horizontal bounds ${view.javaClass.simpleName}:${view.id}",
                    position[0] >= -1 && position[0] + view.width <= width + 1,
                    "x=${position[0]} width=${view.width} screen=$width")
            }
            root.findViewById<IosSegmented>(R.id.segNoise)?.takeIf { it.isShown }?.let {
                checkModeGeometry(HpControlBus.displayedNoiseMode() == NoiseMode.ADAPTIVE)
            }
            listOf(
                Triple(R.id.batteryLeft, fixture.batteryLeft, fixture.chargingLeft),
                Triple(R.id.batteryRight, fixture.batteryRight, fixture.chargingRight),
                Triple(R.id.batteryCase, fixture.batteryCase, fixture.chargingCase)
            ).forEach { (id, level, charging) ->
                root.findViewById<IosBatteryView>(id)?.let { battery ->
                    check("battery $id uses its own reported level", battery.level == level)
                    check("battery $id charging requires a known connected reading",
                        battery.charging == (fixture.connected && level >= 0 && charging))
                }
            }
        }
    )

    private fun battery() = steps(
        0L to {
            fixture.chargingRight = true
            fixture.caseLevel = 8
            fixture.batterySequence++
            activity.sendPreviewBattery()
        },
        250L to {
            check("battery charging is read from the matching ear",
                !root.findViewById<IosBatteryView>(R.id.batteryLeft).charging &&
                    root.findViewById<IosBatteryView>(R.id.batteryRight).charging)
            check("low case battery keeps its real percentage",
                root.findViewById<IosBatteryView>(R.id.batteryCase).level == 8)
            oldBatteryRequest = activity.lastAppStateRequest
            fixture.batterySession++
            fixture.leftLevel = -1; fixture.rightLevel = -1; fixture.caseLevel = -1
            activity.sendPreviewBattery()
        },
        250L to {
            check("physical reconnect renews the App state request without a disconnect callback",
                activity.lastAppStateRequest != oldBatteryRequest)
            check("reconnected battery waits for a fresh reading",
                root.findViewById<IosBatteryView>(R.id.batteryRight).level == -1 &&
                    !root.findViewById<IosBatteryView>(R.id.batteryRight).charging)
            fixture.leftLevel = 93; fixture.rightLevel = 100; fixture.caseLevel = 8
            activity.sendPreviewBattery(oldBatteryRequest, fixture.batterySession - 1)
            fixture.leftLevel = -1; fixture.rightLevel = -1; fixture.caseLevel = -1
        },
        250L to {
            check("late old-session charging cannot replace the current reading",
                root.findViewById<IosBatteryView>(R.id.batteryRight).level == -1 &&
                    !root.findViewById<IosBatteryView>(R.id.batteryRight).charging)
            fixture.leftLevel = 92; fixture.rightLevel = 99; fixture.caseLevel = 7
            fixture.batterySequence++
            activity.sendPreviewBattery()
        },
        250L to {
            check("new physical battery report restores levels and charging",
                root.findViewById<IosBatteryView>(R.id.batteryLeft).level == 92 &&
                    root.findViewById<IosBatteryView>(R.id.batteryRight).level == 99 &&
                    root.findViewById<IosBatteryView>(R.id.batteryRight).charging &&
                    root.findViewById<IosBatteryView>(R.id.batteryCase).level == 7)
        }
    )

    private fun theme(restored: Boolean) {
        if (restored) {
            results.addAll(File(activity.filesDir, "theme-before-recreate.txt").readLines())
            steps(
                0L to {
                    check("theme change keeps current page",
                        activity.findViewById<TextView>(R.id.tvNavTitle).text == "音频与路径")
                    checkScroll("theme change keeps current scroll", 250)
                    check("theme follows the new configuration",
                        activity.resources.configuration.uiMode and
                            android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                            android.content.res.Configuration.UI_MODE_NIGHT_NO)
                }
            )
            return
        }
        steps(
            0L to { activity.openPage("sounds") },
            500L to {
                root.findViewById<NestedScrollView>(R.id.pageScroll).scrollTo(0, 250)
                checkScroll("theme test starts at requested scroll", 250)
                File(activity.filesDir, "theme-before-recreate.txt").writeText(results.joinToString("\n"))
                awaitingRecreation = true
                activity.intent.putExtra("night", false)
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
            }
        )
    }

    private fun navigation(restored: Boolean) {
        if (restored) {
            try {
                results.addAll(File(activity.filesDir, "navigation-before-recreate.txt").readLines())
                steps(
                    0L to {
                        check("dynamic page survives recreation", activity.findViewById<TextView>(R.id.tvNavTitle).text == "左")
                        activity.findViewById<View>(R.id.btnBack).performClick()
                    },
                    500L to {
                        check("restored dynamic page returns to controls",
                            activity.findViewById<TextView>(R.id.tvNavTitle).text == "控制与手势")
                        activity.findViewById<View>(R.id.btnBack).performClick()
                    },
                    500L to {
                        check("restored stack returns to home",
                            activity.findViewById<TextView>(R.id.tvNavTitle).text == "AirPods Pro")
                        checkScroll("recreated stack retains home scroll", 500)
                        check("recreation leaves one active page", root.childCount == 1)
                    }
                )
            } catch (error: Throwable) { finish(error) }
            return
        }
        steps(
            0L to {
                root.findViewById<NestedScrollView>(R.id.pageScroll).scrollTo(0, 500)
                checkScroll("home starts at requested scroll", 500)
                activity.openPage("sounds")
                activity.openPage("sounds")
            },
            500L to { activity.findViewById<View>(R.id.btnBack).performClick() },
            500L to {
                check("double tap creates one destination",
                    activity.findViewById<TextView>(R.id.tvNavTitle).text == "AirPods Pro")
                checkScroll("back restores home scroll", 500)
                check("back leaves one active page", root.childCount == 1)
                activity.openPage("gestures")
            },
            500L to { edgeGesture(cancelled = true) },
            500L to {
                check("interactive back cancellation keeps current page",
                    activity.findViewById<TextView>(R.id.tvNavTitle).text == "控制与手势")
                edgeGesture(cancelled = false)
            },
            500L to {
                check("interactive back commits to home",
                    activity.findViewById<TextView>(R.id.tvNavTitle).text == "AirPods Pro")
                checkScroll("interactive back restores home scroll", 500)
                activity.openPage("gestures")
            },
            500L to {
                views().filterIsInstance<IosRow>().first { it.choiceKey() == "press_hold_left" }.performClick()
            },
            500L to {
                check("dynamic hold page opens", activity.findViewById<TextView>(R.id.tvNavTitle).text == "左")
                val options = views().filterIsInstance<IosOptionRow>()
                val modes = options.filter { it.contentDescription.startsWith("通透") ||
                    it.contentDescription.startsWith("自适应") || it.contentDescription.startsWith("降噪") }
                options.first { it.contentDescription.startsWith("Siri") }.performClick()
                check("assistant collapses mode section", modes.none { it.isShown })
                options.first { it.contentDescription.startsWith("聆听模式") }.performClick()
                check("listening restores mode section", modes.all { it.isShown })
                modes.first { it.contentDescription.startsWith("通透") }.performClick()
                val twoModes = fixture.mask
                modes.first { it.contentDescription.startsWith("自适应") }.performClick()
                check("hold selection retains at least two modes", fixture.mask == twoModes &&
                    Integer.bitCount(fixture.mask) == 2)
                File(activity.filesDir, "navigation-before-recreate.txt").writeText(results.joinToString("\n"))
                awaitingRecreation = true
                activity.recreate()
            }
        )
    }

    /** Probe a real overlapping frame: a colored outgoing layer must not leak through. */
    private fun checkPageSurface(frame: String) {
        check("$frame has two actual transition layers", root.childCount == 2)
        val below = root.getChildAt(0)
        val above = root.getChildAt(1)
        val x = (above.left + above.translationX).toInt() + 1
        val y = root.height / 2
        check("$frame probe lies inside both pages",
            x in 0 until root.width && x < below.right + below.translationX)
        val background = above.background
        val foreground = below.foreground
        fun pixel(): Int {
            val bitmap = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            canvas.translate(-x.toFloat(), -y.toFloat())
            root.draw(canvas)
            return bitmap.getPixel(0, 0).also { bitmap.recycle() }
        }
        val expected = androidx.core.content.ContextCompat.getColor(activity, R.color.hp_grouped_bg)
        try {
            below.foreground = android.graphics.drawable.ColorDrawable(android.graphics.Color.MAGENTA)
            check("$frame page margin occludes the underlying page", pixel() == expected)
            above.background = null
            check("$frame probe detects the original transparent-page defect", pixel() != expected)
        } finally {
            above.background = background
            below.foreground = foreground
        }
        val bitmap = android.graphics.Bitmap.createBitmap(root.width, root.height,
            android.graphics.Bitmap.Config.ARGB_8888)
        root.draw(android.graphics.Canvas(bitmap))
        File(activity.filesDir, "page_transition-$frame.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    private fun pageTransition(restored: Boolean) {
        if (restored) {
            try {
                results.addAll(File(activity.filesDir, "page-transition-before-recreate.txt").readLines())
                check("recreation during a transition keeps only the selected route",
                    root.childCount == 1 && root.getChildAt(0).translationX == 0f &&
                        activity.findViewById<TextView>(R.id.tvNavTitle).text == "AirPods Pro")
                check("page-only regression never writes headset settings",
                    fixture.strengthWrites == 0 && fixture.modeWrites == 0 && fixture.toggleWrites == 0)
                finish()
            } catch (error: Throwable) { finish(error) }
            return
        }
        var outgoing: View? = null
        steps(
            0L to {
                outgoing = root.getChildAt(0)
                activity.openPage("sounds")
                check("push places the incoming page above home",
                    root.childCount == 2 && root.getChildAt(0) === outgoing)
            },
            100L to { checkPageSurface("forward") },
            400L to {
                check("finished push removes home", root.childCount == 1 && root.getChildAt(0).translationX == 0f)
                outgoing = root.getChildAt(0)
                activity.findViewById<View>(R.id.btnBack).performClick()
                check("back keeps the outgoing page above its destination",
                    root.childCount == 2 && root.getChildAt(1) === outgoing)
            },
            100L to { checkPageSurface("back") },
            400L to {
                check("finished back leaves one aligned home page",
                    root.childCount == 1 && root.getChildAt(0).translationX == 0f)
                activity.openPage("gestures")
            },
            400L to {
                views().filterIsInstance<IosRow>().first { it.choiceKey() == "press_hold_left" }.performClick()
            },
            100L to { checkPageSurface("dynamic") },
            400L to { edgeGesture(cancelled = true) },
            300L to {
                check("cancelled edge-back removes its temporary underlying page",
                    root.childCount == 1 && root.getChildAt(0).translationX == 0f &&
                        activity.findViewById<TextView>(R.id.tvNavTitle).text == "左")
                edgeGesture(cancelled = false)
            },
            300L to {
                check("completed edge-back leaves one aligned page",
                    root.childCount == 1 && root.getChildAt(0).translationX == 0f &&
                        activity.findViewById<TextView>(R.id.tvNavTitle).text == "控制与手势")
                activity.findViewById<View>(R.id.btnBack).performClick()
                check("recreation interrupts an actual in-flight transition", root.childCount == 2)
                File(activity.filesDir, "page-transition-before-recreate.txt").writeText(results.joinToString("\n"))
                awaitingRecreation = true
                activity.recreate()
            }
        )
    }

    private fun wide() = steps(
        0L to {
            val sidebar = activity.findViewById<ViewGroup>(R.id.categorySidebar)
            check("840dp category pane is present", sidebar != null)
            (0 until sidebar.childCount).map { sidebar.getChildAt(it) }.first { it.tag == "sounds" }.performClick()
        },
        400L to {
            root.findViewById<NestedScrollView>(R.id.pageScroll).scrollTo(0, 250)
            val sidebar = activity.findViewById<ViewGroup>(R.id.categorySidebar)
            (0 until sidebar.childCount).map { sidebar.getChildAt(it) }.first { it.tag == "gestures" }.performClick()
        },
        400L to {
            val sidebar = activity.findViewById<ViewGroup>(R.id.categorySidebar)
            (0 until sidebar.childCount).map { sidebar.getChildAt(it) }.first { it.tag == "sounds" }.performClick()
        },
        400L to {
            check("category restores its own detail scroll",
                root.findViewById<NestedScrollView>(R.id.pageScroll).scrollY == 250)
        }
    )
}
