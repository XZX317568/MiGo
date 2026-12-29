package me.hyperpods.bridge.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.BuildConfig

class NativeUiLifecycleContractTest {
    private fun file(path: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(dir, path)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        error(path)
    }
    private fun source(name: String) = file("src/main/java/me/hyperpods/bridge/$name.kt")

    @Test fun appRoutesHaveTheirOwnOpaqueSurfaceIncludingDynamicPages() {
        val page = source("ui/MainActivity").substringAfter("private fun buildPageView(")
            .substringBefore("private fun animatePush(")
        assertTrue(page.contains("entry.builder?.invoke(this)"))
        assertTrue(page.contains("view.setBackgroundColor(ContextCompat.getColor(this, pageBackground(entry.key)))"))
        val background = source("ui/MainActivity").substringAfter("private fun pageBackground(")
            .substringBefore("/** Reserve both sides")
        assertTrue(background.contains("\"system_enhancements\" -> R.color.hp_support_page_bg"))
        assertTrue(background.contains("\"bluetooth_preview\", \"native_battery_preview\" -> R.color.hp_bt_preview_bg"))
        assertTrue("Other routes keep their opaque grouped surface", background.contains("else -> R.color.hp_grouped_bg"))
    }

    @Test fun appBackNavigationRevealsTheDestinationUnderTheOutgoingPage() {
        val render = source("ui/MainActivity").substringAfter("private fun renderPage(")
            .substringBefore("private fun restorePagePosition(")
        assertTrue(render.contains("pageContainer.addView(view, if (animate && !forward && previous != null) 0"))
    }

    @Test fun stoppingTheActivitySettlesAndRemovesInterruptedPageLayers() {
        val app = source("ui/MainActivity")
        val stop = app.substringAfter("override fun onStop()").substringBefore("override fun onDestroy()")
        assertTrue(stop.contains("finishPageTransition()"))
        val cleanup = app.substringAfter("private fun finishPageTransition()")
            .substringBefore("override fun dispatchTouchEvent(")
        assertTrue(cleanup.contains("page.animate().withEndAction(null).cancel()"))
        assertTrue(cleanup.contains("if (page !== current) pageContainer.removeView(page)"))
        assertTrue(cleanup.contains("else page.translationX = 0f"))
        assertTrue(cleanup.contains("navigating = false"))
    }

    @Test fun adaptiveTouchCommitsOnlyAfterReleaseAndCancelsAcrossSessions() {
        val s = source("ui/IosRow")
        assertTrue(s.contains("if (!sliderDragging) handler.postDelayed"))
        assertTrue(s.contains("sliderSession = HpControlBus.sessionToken()"))
        assertTrue(s.contains("ACTION_CANCEL"))
        assertTrue(s.contains("session != HpControlBus.sessionToken()"))
        assertTrue(source("ui/MainActivity").contains("if (!connected) HpControlBus.invalidateSession()"))
    }

    @Test fun nativeNavigationOwnsRestorableRoutes() {
        val native = source("xposed/NativePreferenceNavigator")
        listOf("setPreferenceScreen", "onSaveInstanceState", "onRestoreInstanceState",
            "registerOnBackInvokedCallback", "unregisterOnBackInvokedCallback",
            "registerPage", "stack.addAll(previous)", "restoreWideLayout").forEach {
            assertTrue(it, native.contains(it))
        }
    }

    @Test fun nativeRowsUseHostComponentsAndTrackTouchSession() {
        val native = source("xposed/FeatureUiInjector")
        val strength = source("xposed/NativeAdaptiveStrength")
        assertTrue(strength.contains("view.useExternalSource(object : ListeningRowSource"))
        assertFalse(native.contains("hyperpods_adaptive_strength"))
        assertTrue(source("xposed/SettingsInjector").contains("strengthEpoch++"))
        assertTrue(source("xposed/NativeFeaturePageSession").contains("controlEpoch++"))
        assertFalse(native.contains("showAdaptiveStrengthDialog"))
        assertFalse(native.contains("moreHiddenGroups"))
    }

    @Test fun repeatEntryRetriesInjectionAfterFragmentViewBecomesVisible() {
        val page = source("xposed/NativeFeaturePageSession")
        val onUi = page.substringAfter("fun onFragmentUi(")
            .substringBefore("private fun addPrefsToFunctionSettings(")
        assertTrue(onUi.contains("val expectedUi = ++pageUiSeq"))
        assertTrue(onUi.contains("val activated = activatePage(fragment, ctx)"))
        assertTrue("only a visible, authorized page builds preferences", onUi.contains("if (activated) try {"))
        assertTrue(onUi.contains("expectedUi != pageUiSeq || expectedEpoch != pageEpoch || activeFragment !== fragment"))
        assertTrue(onUi.contains("injectWhenVisible.run()"))
        assertTrue("cold entry and retained-page resume share the bounded retry",
            onUi.contains("(!activated || nativeNavigator == null) && attempt < 4"))
        assertTrue(onUi.contains("longArrayOf(150L, 200L, 350L, 500L)[attempt++]"))
        assertTrue(onUi.contains("initializationPending?.let(mainHandler::removeCallbacks)"))
        assertTrue(onUi.contains("mainHandler.postDelayed(this, delay)"))
        assertTrue(page.substringAfter("fun releasePage()").contains("pageUiSeq++"))
        assertTrue(page.substringAfter("internal fun pause()").contains("pageUiSeq++"))
    }

    @Test fun nativeAdaptiveRowUsesOwnedHostSurfaceAndFollowsNavigation() {
        val native = source("xposed/NativePreferenceNavigator")
        listOf("groups[\"listen\"]?.let { attachInlineListening(it) }",
            "content.indexOfChild(preferenceBranch)", "move(group, inlineScreen)",
            "listOfNotNull(inlineListeningScreen) + pages.values.map", "isHome && inlineListeningGroup",
            "surface.binding.bind()", "inlineBinding?.close()", "NativePreferenceBinding(",
            "\"addExtraPaddingObserver\" else \"removeExtraPaddingObserver\"")
            .forEach { assertTrue(it, native.contains(it)) }
        assertFalse(native.contains("call(fragment, \"onCreateAdapter\", inlineScreen)"))
        assertFalse(native.contains("call(adapter, \"initAttr\", context)"))
    }

    @Test fun nativeGeometryUsesCompleteHostSubtreeAndContinuousInsetDispatch() {
        val native = source("xposed/NativePreferenceNavigator")
        listOf("NativeLayoutPolicy.isWide(width", "parent.addOnLayoutChangeListener(listener)",
            "removeWidthListener?.invoke()", "miuix.springback.view.SpringBackLayout",
            "split.addView(branch", "if (scroll.translationY != 0f) scroll.translationY = 0f")
            .forEach { assertTrue(it, native.contains(it)) }
        val injector = source("xposed/FeatureUiInjector")
        assertTrue(injector.contains("onContentInsetChanged"))
        assertTrue(injector.contains("pageSession.nativeNavigator?.onHostGeometryChanged()"))
    }

    @Test fun nativeDetailsOwnOuterScrollAndRestoreHomeChrome() {
        val native = source("xposed/NativePreferenceNavigator")
        listOf("discoverViewport()", "view.visibility = if (isHome) original else View.GONE",
            "NativeScrollPosition.shouldPersistScroll(isHome, pageScrolled)",
            "page.outerY = hostViewport?.scroll?.scrollY ?: 0",
            "NativeScrollPosition.restore(outerY, page.outerTop, it.top)", "putInt(\"outer:$" + "key\", page.outerY)",
            "page.outerY = state.getInt", "view.visibility = original").forEach {
            assertTrue(it, native.contains(it))
        }
        assertTrue(native.contains("audio_share_volume_pre"))
        // 2026-10-19 layout2：宿主「铃声查找」不再单独占一张 1 行卡，改成并进查找卡。
        assertTrue(native.contains("\"RingFind\")?.let { adoptHostRow(it, groups[\"find\"], 200) }"))
    }

    @Test fun nativeTitleRestorationWaitsForLayoutAndRejectsStaleFrames() {
        val native = source("xposed/NativePreferenceNavigator")
        listOf("OnPreDrawListener", "generation == restoreGeneration", "cancelPositionRestore?.invoke()",
            "getExpandState", "HostUiReflection.setExpandState(bar, expandState)", "resetCoordinateScrollView",
            "applyDetailInsets()", "restoreDetailInsets?.invoke()", "updateDetailCoordinateView()",
            "putInt(\"expand:$" + "key\", page.expandState)")
            .forEach { assertTrue(it, native.contains(it)) }
        // 2026-10-19 layout2c/2d + 2026-10-20 flicker1：进二级页不在最上面 / 打开退出闪烁 —— 定海神针。
        listOf(
            "settle >= 2 || frames >= 10",            // 纠正窗口放宽到"稳定为止 / 最多 10 帧"
            "for (delay in longArrayOf(250L, 500L, 800L))", // 迟到的补偿也要纠
            // 2026-10-24 pagetop1：没滑过的收纳页不受标题栏高度限制；封顶只留给已有用户位置的页面
            "NativeScrollPosition.correctionAllowed(",
            "if (!userOwned) hostViewport?.scroll?.scrollTo(0, 0)",
            "stopPreDraw()",
            "!restoreAbandoned",
            // 2026-10-20 barfix1：让位量取**标题栏真实下沿**，不是展开态的 getContentInset().top
            "val barBottom = hostBarBottom()", "val overlap = (barBottom - scroll.top).coerceAtLeast(0)",
            "overlap=\$overlap",                       // 日志里能直接读出补了多少
            // flicker1：进页头几帧只测量不动 padding，避免 331↔0 来回跳（"一闪一闪"的来源）
            "applyDetailInsets(apply = false)",
            "applyDetailInsets(apply = delay >= 500L)",
            // 换屏时临时摘掉条目动画（"一闪一闪"的另一个来源），350ms 后还原
            "suppressItemAnimator()", "call(list, \"setItemAnimator\", null)",
            // 2026-10-20 flicker2：真正的闪是宿主容器 LayoutTransition 的交叉淡入淡出
            "suppressLayoutTransitions()", "layoutTransition = null",
            "layout transitions suppressed on \${saved.size} containers",
            // 2026-10-20 flicker3：回主页时"先闪一下最顶上再跳回原位置" —— 换位期间先隐藏列表，
            // 位置对上再亮出来
            "val blankWhileRestoring = !animatingSwap && (listState != null || outerY > 0)",
            // 2026-10-20 slide1：换屏做成原生那种左右滑动（旧画面淡出后退 + 新内容滑入），
            // 并且必须在系统关动画时退回硬切
            "animateSwap(pendingForward)", "ANIMATOR_DURATION_SCALE",
            "android.animation.AnimatorSet()", "pendingForward = stack.size >= previous.size",
            // slide4：连标题栏一起滑（窗口内容根），不是只滑内容区
            "android.R.id.content", "val sliding: View? = windowRoot ?: scroll",
            // 2026-10-20 bounce1：用户一上手就必须停止一切"还原/纠正"，否则滑两下会被拽回去
            "installTouchWatcher()", "restoreUserTouched = true",
            "val restoreIsCurrent = { samePage() && ownsRestore() && !restoreAbandoned && !restoreUserTouched }",
            "if (!restoreIsCurrent()) {",
            "scaledTouchSlop", "pageScrolled = true",
            // 2026-10-20 blank1：让位与"位置纠正"两套闸；几何稳定两次才落地
            "if (samePage()) applyDetailInsets(apply = delay >= 500L)",
            // 2026-10-20 nodetail1：顶部补偿整体停用（只测量 + 日志），杜绝自造空白
            "补偿已停用", "listTopOnScreen()", "if (scroll.translationY != 0f) scroll.translationY = 0f",
            "if (nowY == want || frames >= 3) runCatching { listView.alpha = 1f }"
        ).forEach { assertTrue("缺少布局纠正的定海神针：$it", native.contains(it)) }
        // 反证：不能再用"强制收起标题"当解法（layout2c 试过，反而在标题栏下留 81px 缺口）
        assertFalse("别再强制二级页收起标题", native.contains("expandState = 0"))
    }

    @Test fun nativeCoordinatesAreRestoredAfterLayoutBeforeComputingScrollTarget() {
        val native = source("xposed/NativePreferenceNavigator")
        val restore = native.substringAfter("private fun restorePosition(")
            .substringBefore("private fun installTouchWatcher(")
        val beforeCorrection = restore.substringBefore("fun correct(force: Boolean)")
        // MIUIX 的 offsetTopAndBottom 会被换屏布局覆盖。旧版仅在这里 reset，一直停在 top=0。
        assertFalse(beforeCorrection.contains("\"resetCoordinateScrollView\""))
        assertFalse(beforeCorrection.contains("restoreHostCoordinates()"))
        val correction = restore.substringAfter("fun correct(force: Boolean)")
            .substringBefore("listener = ViewTreeObserver.OnPreDrawListener")
        val touchGate = correction.indexOf("if (scroll != null && restoreIsCurrent())")
        val coordinate = correction.indexOf("restoreHostCoordinates()")
        val target = correction.indexOf("val want = target()")
        val scrolling = correction.indexOf("scroll.scrollTo(0, want)")
        assertTrue("先尊重触摸/取消，再恢复宿主坐标", touchGate >= 0 && coordinate > touchGate)
        assertTrue("必须按恢复后的 top 计算阅读位置", target > coordinate && scrolling > target)
        val preDraw = restore.substringAfter("listener = ViewTreeObserver.OnPreDrawListener")
            .substringBefore("cancelPositionRestore = abandon")
        assertTrue(preDraw.indexOf("HostUiReflection.setExpandState") < preDraw.indexOf("correct(false)"))
        assertTrue("每帧纠正，不能只在第一帧设置坐标", preDraw.contains("correct(false)"))
        assertTrue("宿主迟到的二次布局也走同一纠正", restore.contains("correct(true)"))
    }

    @Test fun nativeTouchObserverPrecedesChildDispatchAndIsReleased() {
        val native = source("xposed/NativePreferenceNavigator")
        val install = native.substringAfter("private fun installTouchWatcher()")
            .substringBefore("private fun viewChain()")
        assertTrue(install.contains("getMethod(\"dispatchTouchEvent\""))
        assertTrue(install.contains("XposedBridge.hookMethod(dispatch"))
        assertTrue(install.contains("beforeHookedMethod"))
        assertTrue(install.contains("closed || param.thisObject !== scroll"))
        assertFalse("Do not replace the host listener", install.contains("setOnTouchListener"))
        assertFalse("Do not consume or rewrite dispatch results", install.contains("param.result"))
        assertTrue(native.substringAfter("fun close()").contains("touchWatch?.unhook()"))
    }

    @Test fun nativeCoordinateRestoreKeepsPositioningOwnedByTheHost() {
        val helper = source("xposed/NativePreferenceNavigator")
            .substringAfter("private fun restoreHostCoordinates()")
            .substringBefore("private fun restorePosition(")
        assertTrue(helper.contains("call(bar, \"resetCoordinateScrollView\", view)"))
        assertTrue(helper.contains("view = view.parent as? View"))
        listOf("setPadding", "translationY", "offsetTopAndBottom", "registerCoordinateScrollView",
            "hostBarBottom", "scrollTo").forEach {
            assertFalse("不能自造顶部补偿或注册不属于我们的祖先：$it", helper.contains(it))
        }
    }

    @Test fun nativeScrollCompatibilityUsesTheActualAncestorAndKeepsNewInsetsHostOwned() {
        val selector = source("xposed/NativeScrollHost")
        assertTrue(selector.contains("androidx.core.widget.NestedScrollView"))
        assertTrue(selector.contains("miuix.core.widget.NestedScrollView"))
        assertTrue(selector.contains("current = current.superclass"))
        assertFalse(selector.contains("Class.forName"))
        assertFalse(selector.contains("SDK_INT"))
        val native = source("xposed/NativePreferenceNavigator")
        val discover = native.substringAfter("private fun discoverViewport()")
            .substringBefore("private fun savePosition()")
        assertTrue(discover.contains("NativeScrollHost.kindOf(parent.javaClass)"))
        assertTrue(discover.contains("scroll host unsupported:"))
        val insets = native.substringAfter("private fun updateDetailCoordinateView()")
            .substringBefore("private fun applyDetailInsets(")
        assertTrue(insets.contains("viewport.kind == NativeScrollHost.Kind.ANDROIDX"))
        assertTrue(insets.contains("requestDispatchContentInset"))
    }

    @Test fun moreContainsExtensionsAndHomeHasSingleEntry() {
        val home = file("src/main/res/layout/page_home.xml")
        assertEquals(1, Regex("""hpPage="more"""").findAll(home).count())
        val more = file("src/main/res/layout/page_more.xml")
        // nativeui30 删掉了「手势」入口：它通向的 page_dial 已删（两行都搬走了），
        // 「控制与手势」本身在主页有官方那一行（row_controls_gestures），不靠这里。
        val pages = listOf("lab", "onboarding", "experiments", "about")
        assertEquals(pages, Regex("""hpPage="([^"]+)"""").findAll(more).map { it.groupValues[1] }.toList())
        pages.forEach { page ->
            assertFalse(page, home.contains("""hpPage="$page""""))
        }
        assertTrue(home.contains("hpPage=\"calls\""))
        assertFalse(more.contains("hpPage=\"calls\""))
        assertFalse(more.contains("hpPage=\"connect\""))
        assertTrue(home.contains("hpPage=\"connect\""))
        assertFalse(home.contains("hpFeature=\"switch:auto_connect\""))
        assertFalse(home.contains("hpFeature=\"switch:multi_device\""))
        val connect = file("src/main/res/layout/page_connect.xml")
        assertTrue(connect.contains("hpFeature=\"switch:auto_connect\""))
        assertTrue(connect.contains("hpFeature=\"switch:multi_device\""))
        // enhanced1: controls without a complete health workflow are explicit experiments.
        assertFalse("更多页只留导航入口", more.contains("toggle:hrm"))
        assertFalse("普通电池页不承诺心率用途", file("src/main/res/layout/page_battery.xml").contains("toggle:hrm"))
        assertTrue("心率实验入口仍可达", file("src/main/res/layout/page_experiments.xml").contains("toggle:hrm"))
    }

    @Test fun previewSourcesAreOptInAndDeliveryRetainsNativeCode() {
        val gradle = file("build.gradle.kts").takeIf { it.contains("hpUiPreview") }
            ?: file("app/build.gradle.kts")
        assertTrue(gradle.contains("""if (project.hasProperty("hpUiPreview"))"""))
        assertTrue(gradle.contains("""if (!project.hasProperty("hpUiPreview")) externalNativeBuild"""))
        assertTrue(gradle.contains("""java.srcDir("src/preview/java")"""))
        assertFalse(file("src/main/AndroidManifest.xml").contains("UiPreviewActivity"))
        val previewManifest = file("src/preview/AndroidManifest.xml")
        assertTrue(previewManifest.contains("android.app.Application"))
        assertTrue("预览必须移除全部宿主组件，而不只是禁用服务",
            previewManifest.contains("""<service tools:node="removeAll" />""") &&
                previewManifest.contains("""<receiver tools:node="removeAll" />""") &&
                previewManifest.contains("""<provider tools:node="removeAll" />"""))
        assertTrue("预览不得申请蓝牙权限",
            previewManifest.contains("""android.permission.BLUETOOTH_CONNECT" tools:node="remove""""))
        listOf("FOREGROUND_SERVICE", "FOREGROUND_SERVICE_CONNECTED_DEVICE", "POST_NOTIFICATIONS",
            "SYSTEM_ALERT_WINDOW", "INTERNET", "REQUEST_INSTALL_PACKAGES").forEach { permission ->
            assertTrue("试验版必须移除 $permission",
                previewManifest.contains("android.permission.$permission\" tools:node=\"remove\""))
        }
        assertTrue("试验版标签必须清楚标为 MiGo 试验版", previewManifest.contains("@string/preview_app_name"))
        assertTrue(gradle.contains("""packaging.resources.excludes += "META-INF/xposed/**""""))
        assertTrue("预览只豁免其已移除组件和权限的静态 lint 误报",
            gradle.contains("disable += setOf(\"ForegroundServiceType\", \"NotificationPermission\")"))
        val activity = file("src/preview/java/me/hyperpods/bridge/ui/ListeningWorkbenchActivity.kt")
        assertTrue(activity.contains("""require(packageName.endsWith(".preview"))"""))
    }

    @Test fun shortDetailSpringUsesHostRangeAndHasPairedCleanup() {
        val native = source("xposed/NativePreferenceNavigator")
        assertTrue(native.contains("NativeShortPageSpring.attach(it) { !isHome }"))
        assertTrue(native.contains("shortPageSpring?.refresh()"))
        assertTrue(native.contains("shortPageSpring?.close()"))
        val spring = source("xposed/NativeShortPageSpring")
        listOf("getScrollRange", "getObjectField(spring, \"mTarget\")",
            "getIntField(spring, \"mSpringBackMode\")", "setSpringBackMode",
            "addOnGlobalLayoutListener", "removeOnGlobalLayoutListener", "if (!isDetail())",
            "scroll.isLayoutRequested", "content.isLayoutRequested").forEach {
            assertTrue(it, spring.contains(it))
        }
        listOf("setEnabled", "setNestedScrollingEnabled", "setOnTouchListener", "scrollTo(",
            "translationY", "setPadding").forEach { assertFalse(it, spring.contains(it)) }
    }

    @Test fun previewCompletionWaitsForTheRecreatedActivity() {
        val scenario = file("src/preview/java/me/hyperpods/bridge/ui/PreviewScenarios.kt")
        assertTrue(scenario.contains("index == actions.lastIndex && !awaitingRecreation"))
        assertTrue(scenario.indexOf("awaitingRecreation = true") < scenario.indexOf("activity.recreate()"))


    }

    @Test fun sessionInvalidationRejectsSameAddressReconnect() {
        val api = object : me.hyperpods.bridge.IAirPodsControl.Default() {
            override fun isConnected() = true
            override fun getConnectedDeviceAddress() = "same-address"
        }
        try {
            HpControlBus.attach(api)
            val old = HpControlBus.sessionToken()
            HpControlBus.invalidateSession()
            val new = HpControlBus.sessionToken()
            assertEquals(old.second, new.second)
            assertNotEquals(old.first, new.first)
        } finally { HpControlBus.attach(null) }
    }

    @Test fun choiceGeometryKeepsReferenceInsetsAndNeutralNavigation() {
        assertTrue(source("ui/MainActivity").contains("R.dimen.hp_choice_top_padding"))
        val options = source("ui/IosOptionRow")
        assertTrue(options.contains("iconView.width + (iconView.layoutParams as LayoutParams).marginEnd"))
        assertTrue(options.contains("iconOffset.toFloat(), paddingRight.toFloat()"))
        assertTrue(file("src/main/res/drawable/hp_ios_chevron_left.xml")
            .contains("""android:strokeColor="@color/hp_label""""))
        assertTrue(file("src/main/res/drawable/hp_ios_check.xml")
            .contains("""android:strokeWidth="1.4""""))
        listOf("transparency", "anc").forEach { mode ->
            if (BuildConfig.PUBLIC_ARTWORK) {
                assertTrue(file("build/generated/publicArtwork/res/drawable/hp_ios_mode_$mode.xml")
                    .contains("@drawable/hp_public_$mode"))
            } else {
                assertTrue(file("src/main/res/drawable/hp_ios_mode_$mode.xml")
                    .contains("""android:scaleX="1.3" android:scaleY="1.15""""))
            }
        }
    }
}
