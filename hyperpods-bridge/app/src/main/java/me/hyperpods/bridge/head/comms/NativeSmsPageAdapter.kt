package me.hyperpods.bridge.head.comms

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Telephony
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * com.android.mms 18.0.0.40 only. Observes the original notification/authentication/navigation;
 * only a new click in its verified native page can create a reply target.
 */
internal class NativeSmsPageAdapter(private val runtime: NativeCommsRuntime, private val sender: NativeSmsAdapter) {
    private val context = runtime.context
    private val loader = runtime.loader
    private val user = Process.myUserHandle()
    @Volatile private var installed = false
    private val sources = ConcurrentHashMap<String, Source>()
    private val notificationSources = ConcurrentHashMap<Int, Source>()
    private val construction = ThreadLocal.withInitial { mutableListOf<Frame?>() }
    private val routers = IdentityHashMap<Activity, Router>()
    private val lists = IdentityHashMap<Activity, Source>()
    private val listTickets = mutableMapOf<String, Source>()
    private val navigation = mutableMapOf<String, Navigation>()
    private val pages = IdentityHashMap<Any, Page>()
    private val views = IdentityHashMap<Any, Pair<View, View.OnAttachStateChangeListener>>()
    private val resumedPages = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private val resumedActivities = java.util.Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())
    private val routerCreate = ThreadLocal<Router?>()
    private val routerResult = ThreadLocal<Router?>()
    private val rowClick = ThreadLocal<Row?>()
    private fun constructionStack() = checkNotNull(construction.get())

    private val routerName = "com.android.mms.ui.OnResultRouterActivity"
    private val listName = "com.android.mms.ui.PrivateConversationListActivity"
    private val singleName = "com.android.mms.ui.PrivateSingleRecipientConversationActivity"
    private val sourceExtra = "me.hyperpods.head.sms_source"
    private val listExtra = "me.hyperpods.head.sms_list"
    private val navigationExtra = "me.hyperpods.head.sms_page"
    private val c1 by lazy { cls("com.android.mms.ui.c1") }
    private val pageClass by lazy { cls("com.android.mms.ui.u2") }
    private val basePage by lazy { cls("y4.a") }

    private inner class Source(val id: String, val epoch: Long, val thread: Any, val contact: Any,
        val threadId: Long, val address: String, val notificationId: Int, val slot: Int, val messageId: Long) {
        val deadline = now() + 120_000L
        val retired = AtomicBoolean(false)
        val claimed = AtomicBoolean(false)
        @Volatile var target: NativeCommsRuntime.Target? = null
        val expiry = Runnable { retire(this) }
        fun valid(): Boolean = installed && !retired.get() && runtime.pageEpoch() == epoch &&
            Process.myUserHandle() == user && now() < deadline && defaultSms() && runCatching {
                long(thread, "a") == threadId && bool(thread, "e") && obj(thread, "b") === contact &&
                    obj(contact, "c") == address
            }.getOrDefault(false)
    }
    private class Frame(val epoch: Long, val thread: Any, val contact: Any, val threadId: Long,
        val address: String, val slot: Int, val sourceId: String = UUID.randomUUID().toString()) {
        var content: PendingIntent? = null
        var contentIntent: Intent? = null
        var notificationId: Int? = null
        var publishing: Publication? = null
    }
    private class Publication(val notification: Notification, val messageId: Long)
    private class Router(val activity: Activity, val source: Source, val original: Intent) {
        var phase = 0 // 0 owned create, 1 actual auth launched, 2 matching successful result, 3 actual list launched
    }
    private class Row(val activity: Activity, val source: Source)
    private class Navigation(val id: String, val source: Source, val list: Activity, val intent: Intent) {
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        var started = false
    }
    private class Page(val owner: Any, val source: Source, val activity: Activity, val origin: Intent, val root: View,
        val container: LinearLayout, val thread: Any, val recipients: Any, val contact: Any, val button: Button) {
        var consumed = false
        var slot = -1
        var subscription = -1
    }

    private fun cls(name: String) = XposedHelpers.findClass(name, loader)
    private fun obj(value: Any, name: String) = XposedHelpers.getObjectField(value, name)
    private fun long(value: Any, name: String) = XposedHelpers.getLongField(value, name)
    private fun bool(value: Any, name: String) = XposedHelpers.getBooleanField(value, name)
    private fun int(value: Any, name: String) = XposedHelpers.getIntField(value, name)
    private fun field(owner: Class<*>, value: Any, name: String) = XposedHelpers.findField(owner, name).get(value)
    private fun now() = SystemClock.elapsedRealtime()
    private fun defaultSms() = Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
    private fun unlocked() = context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false
    private fun addressValid(address: String) = address.isNotBlank() && address.none { it in ";?," || it.isISOControl() }
    private fun matches(intent: Intent, source: Source) = intent.getLongExtra("thread_id", -1) == source.threadId &&
        intent.getLongExtra("threadId", -1) == source.threadId &&
        intent.getStringExtra(sourceExtra) == source.id
    private fun component(intent: Intent, name: String) =
        intent.component?.packageName == context.packageName && intent.component?.className == name

    fun install() {
        val application = context.applicationContext as? Application ?: error("SMS Application required")
        val router = cls(routerName)
        val list = cls(listName)
        val hooks = mutableListOf<XC_MethodHook.Unhook>()
        fun hook(method: Method, before: (XC_MethodHook.MethodHookParam) -> Unit = {},
                 after: (XC_MethodHook.MethodHookParam) -> Unit = {}) {
            hooks += XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (installed) runCatching { before(param) }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (installed) runCatching { after(param) }
                }
            })
        }
        fun method(owner: String, name: String, vararg types: Class<*>) = cls(owner).getDeclaredMethod(name, *types)
        try {
            // Resolve the real outer constructor and only its five-argument content PendingIntent.
            hook(method("com.android.mms.transaction.n", "b", Context::class.java, Intent::class.java,
                Intent::class.java, String::class.java, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!, CharSequence::class.java, Long::class.javaPrimitiveType!!,
                String::class.java, cls("td.a"), Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Uri::class.java, cls("com.miui.smsextra.sdk.ItemExtra"), cls("com.android.mms.transaction.n\$d")),
                before = { p ->
                    val stack = constructionStack()
                    stack.add(null)
                    val epoch = runtime.pageEpoch()
                    if (epoch != null && defaultSms()) {
                        val thread = p.args[10]
                        val contact = thread?.let { obj(it, "b") }
                        val address = contact?.let { obj(it, "c") as? String }
                        if (thread != null && contact != null && address != null && bool(thread, "e") &&
                            long(thread, "a") > 0 && addressValid(address))
                            stack[stack.lastIndex] = Frame(epoch, thread, contact, long(thread, "a"), address, p.args[12] as Int)
                    }
                }, after = {
                    val stack = constructionStack()
                    if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    if (stack.isEmpty()) construction.remove()
                })
            hook(PendingIntent::class.java.getDeclaredMethod("getActivity", Context::class.java,
                Int::class.javaPrimitiveType, Intent::class.java, Int::class.javaPrimitiveType, Bundle::class.java),
                before = { p ->
                    val frame = constructionStack().lastOrNull()
                    val intent = p.args[2] as? Intent
                    if (frame != null && frame.contentIntent == null && intent != null &&
                        (p.args[0] as? Context)?.packageName == context.packageName && p.args[3] == 0x0c000000 &&
                        p.args[4] == null && component(intent, routerName) &&
                        intent.getBooleanExtra("key_is_pending_private_conv", false) &&
                        intent.getLongExtra("thread_id", -1) == frame.threadId &&
                        intent.getLongExtra("threadId", -1) == frame.threadId) {
                        intent.putExtra(sourceExtra, frame.sourceId)
                        frame.contentIntent = intent
                        frame.notificationId = p.args[1] as Int
                        p.setObjectExtra(sourceExtra, frame)
                    }
                }, after = { p ->
                    val frame = p.getObjectExtra(sourceExtra) as? Frame
                    if (frame != null && !p.hasThrowable()) frame.content = p.result as? PendingIntent
                })
            hook(method("com.android.mms.transaction.n", "y", Int::class.javaPrimitiveType!!, Notification::class.java,
                Int::class.javaPrimitiveType!!, cls("td.b"), Long::class.javaPrimitiveType!!),
                before = { p ->
                    val frame = constructionStack().lastOrNull()
                    val note = p.args[1] as? Notification
                    if (frame != null && note != null && frame.content != null && note.contentIntent == frame.content &&
                        frame.notificationId == p.args[0] && frame.slot == p.args[2] && frame.thread === p.args[3] &&
                        bool(frame.thread, "e") && long(frame.thread, "a") == frame.threadId &&
                        obj(frame.thread, "b") === frame.contact && obj(frame.contact, "c") == frame.address &&
                        (p.args[4] as Long) > 0)
                        frame.publishing = Publication(note, p.args[4] as Long)
                }, after = { constructionStack().lastOrNull()?.publishing = null })
            hook(NotificationManager::class.java.getDeclaredMethod("notify", String::class.java,
                Int::class.javaPrimitiveType, Notification::class.java), after = { p ->
                if (p.hasThrowable() || p.args[0] != null) return@hook
                // Any successful replacement retires the old private source, including an
                // ordinary or aggregated notification which cannot earn a new page source.
                notificationSources[p.args[1] as Int]?.let(::retire)
                val frame = constructionStack().lastOrNull()
                val publication = frame?.publishing
                if (!p.hasThrowable() && frame != null && publication != null && p.args[0] == null &&
                    p.args[1] == frame.notificationId && p.args[2] === publication.notification &&
                    runtime.pageEpoch() == frame.epoch) publish(frame, publication)
            })

            hook(router.getDeclaredMethod("onCreate", Bundle::class.java), before = { p ->
                val activity = p.thisObject as Activity
                val intent = activity.intent
                val source = intent.getStringExtra(sourceExtra)?.let(sources::get)
                if (source != null && source.valid() && component(intent, routerName) && matches(intent, source) &&
                    intent.getBooleanExtra("key_is_pending_private_conv", false) && source.claimed.compareAndSet(false, true)) {
                    val owned = Router(activity, source, intent)
                    routers[activity] = owned
                    routerCreate.set(owned)
                }
            }, after = { p ->
                val owned = routerCreate.get()
                routerCreate.remove()
                if (owned != null && (p.hasThrowable() || owned.phase != 1)) retire(owned.source)
            })
            hook(router.getMethod("startActivityForResult", Intent::class.java, Int::class.javaPrimitiveType),
                before = { p ->
                    val owned = routerCreate.get()
                    val intent = p.args[0] as? Intent
                    if (owned != null && p.thisObject === owned.activity && owned.phase == 0 && owned.source.valid() &&
                        p.args[1] == 100 && intent?.component?.packageName == "com.android.settings" &&
                        intent.component?.className == "com.android.settings.PrivacyPasswordConfirmLockPattern" &&
                        intent.action == "android.app.action.PRIVACY_PASSWORD_CONFIRM_PASSWORD" &&
                        intent.getStringExtra("android.intent.extra.shortcut.NAME") == context.packageName)
                        p.setObjectExtra(sourceExtra, owned)
                }, after = { p ->
                    (p.getObjectExtra(sourceExtra) as? Router)?.let {
                        if (p.hasThrowable()) retire(it.source) else it.phase = 1
                    }
                })
            hook(router.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Intent::class.java), before = { p ->
                val owned = routers[p.thisObject]
                if (owned != null) {
                    if (owned.phase == 1 && owned.source.valid() && p.args[0] == 100 && p.args[1] == Activity.RESULT_OK &&
                        owned.activity.intent === owned.original && matches(owned.original, owned.source)) {
                        owned.phase = 2
                        routerResult.set(owned)
                    } else retire(owned.source)
                }
            }, after = { p ->
                val owned = routerResult.get()
                routerResult.remove()
                if (owned != null && (p.hasThrowable() || owned.phase != 3)) retire(owned.source)
            })
            val startMethods = linkedSetOf(router.getMethod("startActivity", Intent::class.java),
                list.getMethod("startActivity", Intent::class.java),
                list.getMethod("startActivity", Intent::class.java, Bundle::class.java))
            startMethods.forEach { start -> hook(start, before = { p ->
                val intent = p.args[0] as? Intent
                val owned = routerResult.get()
                if (intent != null && owned != null && p.thisObject === owned.activity && owned.phase == 2 &&
                    intent === owned.original && owned.source.valid() && component(intent, listName) && matches(intent, owned.source)) {
                    val ticket = UUID.randomUUID().toString()
                    intent.putExtra(listExtra, ticket)
                    p.setObjectExtra(listExtra, ticket to owned)
                }
                val row = rowClick.get()
                val nav = intent?.getStringExtra(navigationExtra)?.let(navigation::get)
                if (row != null && p.thisObject === row.activity && nav?.list === row.activity && nav.source === row.source &&
                    nav.intent === intent && row.source.valid()) p.setObjectExtra(navigationExtra, nav)
            }, after = { p ->
                @Suppress("UNCHECKED_CAST")
                val request = p.getObjectExtra(listExtra) as? Pair<String, Router>
                if (request != null) {
                    if (p.hasThrowable()) retire(request.second.source)
                    else { listTickets[request.first] = request.second.source; request.second.phase = 3 }
                }
                (p.getObjectExtra(navigationExtra) as? Navigation)?.let {
                    if (p.hasThrowable()) retire(it.source) else it.started = true
                }
            }) }
            val fragmentStart = cls("b5.k0").getMethod("startActivity", Intent::class.java)
            hook(fragmentStart, before = { p ->
                val row = rowClick.get()
                val intent = p.args[0] as? Intent
                val nav = intent?.getStringExtra(navigationExtra)?.let(navigation::get)
                if (row != null && cls("b5.k0").isInstance(p.thisObject) &&
                    XposedHelpers.callMethod(p.thisObject, "getActivity") === row.activity &&
                    nav?.list === row.activity && nav.source === row.source && nav.intent === intent &&
                    row.source.valid()) p.setObjectExtra(navigationExtra, nav)
            }, after = { p ->
                (p.getObjectExtra(navigationExtra) as? Navigation)?.let {
                    if (p.hasThrowable()) retire(it.source) else it.started = true
                }
            })
            fun bindList(activity: Activity) {
                val intent = activity.intent
                val ticket = intent.getStringExtra(listExtra) ?: return
                val source = listTickets.remove(ticket) ?: return
                if (source.valid() && matches(intent, source)) lists[activity] = source else retire(source)
            }
            hook(list.getDeclaredMethod("onCreate", Bundle::class.java), after = { p ->
                if (!p.hasThrowable()) bindList(p.thisObject as Activity)
            })
            hook(list.getDeclaredMethod("onNewIntent", Intent::class.java), before = { p ->
                retireActivity(p.thisObject as Activity)
            }, after = { p -> if (!p.hasThrowable()) bindList(p.thisObject as Activity) })
            hook(method("com.android.mms.ui.activity.phone.activity.SingleRecipientConversationActivity", "onNewIntent",
                Intent::class.java), before = { p -> retireActivity(p.thisObject as Activity) })

            hook(method("b5.e", "onClick", View::class.java), before = { p ->
                val holder = p.thisObject
                val listener = obj(holder, "z")
                val fragment = listener?.takeIf { cls("b5.k0\$e").isInstance(it) }?.let { obj(it, "a") }
                    ?.takeIf { cls("b5.k0").isInstance(it) }
                val activity = fragment?.let { XposedHelpers.callMethod(it, "getActivity") } as? Activity
                val source = activity?.let(lists::get)
                if (source != null) {
                    val conversation = obj(holder, "x")
                    if (!bool(holder, "u") && source.valid() && resumedActivities.contains(activity) &&
                        conversation != null && XposedHelpers.callMethod(conversation, "isPrivate") == true &&
                        XposedHelpers.callMethod(conversation, "getThreadId") == source.threadId)
                        rowClick.set(Row(activity, source))
                    else retire(source)
                }
            }, after = { p ->
                val row = rowClick.get()
                rowClick.remove()
                if (row != null && p.hasThrowable()) retire(row.source)
            })
            listOf("com.android.mms.ui.ComposeMessageRouterActivity", "u4.u").forEach { factory ->
                hook(method(factory, "B", Context::class.java, Long::class.javaPrimitiveType!!), after = { p ->
                    val row = rowClick.get()
                    val intent = p.result as? Intent
                    if (row != null && !p.hasThrowable() && intent != null && p.args[0] === row.activity &&
                        p.args[1] == row.source.threadId && intent.getLongExtra("thread_id", -1) == row.source.threadId &&
                        row.source.valid()) {
                        val id = UUID.randomUUID().toString()
                        intent.putExtra(navigationExtra, id)
                        navigation[id] = Navigation(id, row.source, row.activity, intent)
                        runtime.main.postDelayed({ navigation[id]?.let { retire(it.source) } }, 5_000L)
                    }
                })
            }
            hook(pageClass.getDeclaredMethod("V0", View::class.java), after = { p ->
                if (!p.hasThrowable()) {
                    watchView(p.thisObject, p.args[0] as View)
                    recheck(p.thisObject)
                }
            })
            hook(pageClass.getDeclaredMethod("U0", Bundle::class.java), after = { p ->
                if (!p.hasThrowable()) tryBind(p.thisObject)
            })
            hook(pageClass.getDeclaredMethod("onResume"), after = { p ->
                if (!p.hasThrowable()) { resumedPages.add(p.thisObject); tryBind(p.thisObject) }
            })
            listOf("onPause", "onStop", "onDestroyView", "onDestroy").forEach { name ->
                hook(pageClass.getDeclaredMethod(name), before = { p -> retirePage(p.thisObject) })
            }
            hook(method("com.android.mms.ui.c0", "l3", Long::class.javaPrimitiveType!!),
                before = { p ->
                    if (pageClass.isInstance(p.thisObject)) {
                        // U0 -> k3 -> l3 also initializes a page's first A0. It earns no
                        // send permission; the bounded landing still validates that A0.
                        if (pages.containsKey(p.thisObject)) retirePage(p.thisObject)
                        else pageIntent(p.thisObject)?.getStringExtra(navigationExtra)?.let(navigation::get)?.let { nav ->
                            if (!nav.source.valid() || now() >= nav.deadline || p.args[0] != nav.source.threadId)
                                retire(nav.source)
                        }
                    }
                })
            listOf("A1" to emptyArray<Class<*>>(), "Q2" to emptyArray(),
                "y" to arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)).forEach { (name, args) ->
                hook(c1.getDeclaredMethod(name, *args), after = { p -> recheck(p.thisObject) })
            }
            listOf("o", "p", "q").forEach { inner ->
                hook(method("com.android.mms.ui.c1\$$inner", "onClick", View::class.java),
                    after = { p -> obj(p.thisObject, "a")?.let(::recheck) })
            }
            hook(method("u4.h0", "f", Any::class.java), after = { p ->
                if (int(p.thisObject, "a") == 0) obj(p.thisObject, "b")?.let(::recheck)
            })
            application.registerActivityLifecycleCallbacks(lifecycle)
            runtime.pageInvalidated.add(::retireExpired)
            installed = true
        } catch (failure: Throwable) {
            hooks.forEach { runCatching { it.unhook() } }
            throw failure
        }
    }

    private fun publish(frame: Frame, publication: Publication) {
        val id = frame.notificationId ?: return
        val source = Source(frame.sourceId, frame.epoch, frame.thread, frame.contact, frame.threadId,
            frame.address, id, frame.slot, publication.messageId)
        if (!source.valid() || sources.putIfAbsent(source.id, source) != null) return
        notificationSources.put(id, source)?.let(::retire)
        if (sources.size > 32) sources.values.minByOrNull { it.deadline }?.let(::retire)
        runtime.main.postDelayed(source.expiry, 120_000L)
    }
    private fun retire(source: Source) {
        if (!source.retired.compareAndSet(false, true)) return
        source.target?.let { it.gate.invalidate(); it.preparation.cancel() }
        sources.remove(source.id, source)
        notificationSources.remove(source.notificationId, source)
        runtime.main.removeCallbacks(source.expiry)
        runtime.onMain {
            source.target?.let { runtime.remove(it.id) }
            routers.entries.removeAll { it.value.source === source }
            lists.entries.removeAll { it.value === source }
            listTickets.entries.removeAll { it.value === source }
            navigation.entries.removeAll { it.value.source === source }
            pages.values.filter { it.source === source }.toList().forEach { page ->
                page.button.setOnClickListener(null)
                page.container.removeView(page.button)
                pages.remove(page.owner)
                unwatch(page.owner)
                resumedPages.remove(page.owner)
            }
            views.keys.toList().filter { owner ->
                !pages.containsKey(owner) && pageIntent(owner)?.getStringExtra(navigationExtra)?.let(navigation::get) == null
            }.forEach(::unwatch)
        }
    }
    private fun retireExpired() { sources.values.filter { !it.valid() }.toList().forEach(::retire) }
    private fun pageIntent(owner: Any) = runCatching { field(basePage, owner, "d") as? Intent }.getOrNull()
    private fun watchView(owner: Any, root: View) {
        val nav = pageIntent(owner)?.getStringExtra(navigationExtra)?.let(navigation::get) ?: return
        if (!nav.source.valid()) { retire(nav.source); return }
        unwatch(owner)
        val listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { tryBind(owner) }
            override fun onViewDetachedFromWindow(v: View) { retirePage(owner) }
        }
        views[owner] = root to listener
        root.addOnAttachStateChangeListener(listener)
        tryBind(owner)
    }
    private fun unwatch(owner: Any) {
        views.remove(owner)?.let { (view, listener) -> view.removeOnAttachStateChangeListener(listener) }
    }
    private fun tryBind(owner: Any) {
        if (pages.containsKey(owner) || !resumedPages.contains(owner)) return
        val intent = pageIntent(owner) ?: return
        val nav = intent.getStringExtra(navigationExtra)?.let(navigation::get) ?: return
        val source = nav.source
        val activity = XposedHelpers.callMethod(owner, "getActivity") as? Activity ?: return
        val root = field(basePage, owner, "e") as? View ?: return
        if (!root.isAttachedToWindow || !resumedActivities.contains(activity)) return
        val container = field(c1, owner, "T") as? LinearLayout
        // The host may attach its View before asynchronous native thread initialization.
        val thread = field(c1, owner, "A0") ?: return
        val recipients = thread?.let { obj(it, "c") }
        val contact = (recipients as? List<*>)?.singleOrNull()
        val slot = field(c1, owner, "f1") as? Int ?: -1
        val subscription = sender.subscriptionId(slot)
        if (!source.valid() || now() >= nav.deadline || activity.isFinishing ||
            !unlocked() || !(activity === nav.list || cls(singleName).isInstance(activity) && nav.started) ||
            intent.getLongExtra("thread_id", -1) != source.threadId ||
            container == null || container.id != 0x7f0a03e5 || root.findViewById<View>(container.id) !== container ||
            long(thread, "b") != source.threadId || !bool(thread, "q") ||
            contact == null || obj(contact, "c") != source.address || subscription == null || subscription < 0) {
            retire(source)
            return
        }
        val button = Button(activity).apply {
            text = localized(activity, "点头口述回复", "Dictate a reply")
            contentDescription = localized(activity, "为当前会话开始一次回复，点头开始口述，回读后再次点头发送",
                "Start a reply to this conversation. Nod to dictate, then nod again after the readback to send.")
            minHeight = (48 * resources.displayMetrics.density + .5f).toInt()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val page = Page(owner, source, activity, intent, root, container, thread, recipients, contact, button)
        pages[owner] = page
        navigation.remove(nav.id)
        lists.remove(nav.list)
        container.addView(button, 0)
        button.setOnClickListener { start(page) }
    }
    private fun current(page: Page): Boolean = Looper.myLooper() == Looper.getMainLooper() && runCatching {
        page.source.valid() && pages[page.owner] === page && resumedPages.contains(page.owner) &&
            resumedActivities.contains(page.activity) && !page.activity.isFinishing && !page.activity.isDestroyed &&
            page.root.isAttachedToWindow && page.root.isShown && unlocked() &&
            pageIntent(page.owner) === page.origin && page.origin.getLongExtra("thread_id", -1) == page.source.threadId &&
            field(basePage, page.owner, "e") === page.root && field(c1, page.owner, "T") === page.container &&
            field(c1, page.owner, "A0") === page.thread && long(page.thread, "b") == page.source.threadId &&
            bool(page.thread, "q") && obj(page.thread, "c") === page.recipients &&
            (page.recipients as? List<*>)?.singleOrNull() === page.contact &&
            obj(page.contact, "c") == page.source.address && currentSim(page)
    }.getOrDefault(false)
    private fun currentSim(page: Page): Boolean {
        val slot = field(c1, page.owner, "f1") as? Int ?: return false
        val subscription = sender.subscriptionId(slot) ?: return false
        return subscription >= 0 && (!page.consumed || slot == page.slot && subscription == page.subscription)
    }
    private fun localized(activity: Activity, zh: String, en: String) =
        if (activity.resources.configuration.locales[0]?.language == "zh") zh else en
    private fun start(page: Page) {
        if (page.consumed || !current(page)) { retire(page.source); return }
        page.slot = field(c1, page.owner, "f1") as? Int ?: -1
        page.subscription = sender.subscriptionId(page.slot) ?: -1
        if (page.subscription < 0) { retire(page.source); return }
        page.consumed = true
        page.button.isEnabled = false
        val suffix = page.source.address.filter(Char::isLetterOrDigit).takeLast(4)
        if (suffix.isBlank()) { retire(page.source); return }
        val target = sender.pageTarget(page.source.address, page.slot, page.subscription,
            localized(page.activity, "号码尾号$suffix", "Number ending in $suffix"),
            { current(page) }, { retire(page.source) })
        page.source.target = target
        if (!runtime.offerPageReply(target)) {
            retire(page.source)
            Toast.makeText(page.activity, localized(page.activity, "当前无法开始口述回复，请检查耳机和头部动作设置",
                "Cannot start a reply. Check your earbuds and head gesture settings."), Toast.LENGTH_LONG).show()
        }
    }
    private fun recheck(owner: Any) {
        pages[owner]?.let { if (!current(it)) retire(it.source) }
    }
    private fun retirePage(owner: Any) {
        resumedPages.remove(owner)
        val source = pages[owner]?.source ?: pageIntent(owner)?.getStringExtra(navigationExtra)?.let(navigation::get)?.source
        source?.let(::retire)
        unwatch(owner)
    }
    private fun retireActivity(activity: Activity) {
        lists[activity]?.let(::retire)
        pages.values.filter { it.activity === activity }.toList().forEach { retire(it.source) }
        navigation.values.filter { it.list === activity }.toList().forEach { retire(it.source) }
    }
    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            resumedActivities.add(activity)
            views.keys.toList().forEach(::tryBind)
        }
        override fun onActivityPaused(activity: Activity) {
            resumedActivities.remove(activity)
            pages.values.filter { it.activity === activity }.toList().forEach { retire(it.source) }
            val source = lists[activity]
            if (source != null && navigation.values.none {
                it.list === activity && it.source === source && it.started && now() < it.deadline && it.source.valid()
            }) retire(source)
        }
        override fun onActivityDestroyed(activity: Activity) {
            resumedActivities.remove(activity)
            routers.remove(activity)?.takeIf { it.phase != 3 }?.let { retire(it.source) }
            retireActivity(activity)
        }
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }
}
