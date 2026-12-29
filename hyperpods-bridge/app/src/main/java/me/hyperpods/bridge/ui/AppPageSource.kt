package me.hyperpods.bridge.ui

/**
 * App 每个页面的**出处** —— 与注入侧的 `SECTION_APPLE_SOURCE` 同一个用意：
 * "按官方的来"要能逐页说清楚"这一页是照官方做的，还是我们自己加的"。
 *
 * 取值只有两类：
 *   · "Apple：…" —— 官方材料里有对应页面（依据图/文档见 docs/apple-ref/README.md）
 *   · "自有：…"   —— Apple 的设置里没有这一页，是我们真能控制、故意加出来的（要说得出为什么）
 *
 * `AppPageSourceTest` 钉住它与 res/layout/page_*.xml 一一对应：加了页面却忘了说出处，测试就红。
 */
internal val APP_PAGE_SOURCE: LinkedHashMap<String, String> = linkedMapOf(
    "more" to "自有：帮助与设置；使用引导、检测与修复、HyperPods 信息。日常扩展各有明确入口。",
    "experiments" to "自有：未完成实机验收的头部动作、显式小爱 Root 测试和通透调音；各功能独立启用，不主动申请权限。",
    "onboarding" to "自有：可跳过的首次使用引导，依次介绍免费功能、按需连接与已开放的系统增强；" +
        "先完成配对、读取和可用控制，蓝牙与通知权限由用户主动触发，" +
        "已有用户升级不强制重看，可从更多设置重新打开。",
    "system_enhancements" to "自有：系统增强状态、暂停与恢复，以及系统增强配置清单与技术详情。",
    "bluetooth_preview" to "自有：系统蓝牙详情页静态效果图，复用真实共享模式控件离线渲染；" +
        "定格自适应选中、关闭收起、图标原位展开为强度滑块的状态。图片随中英与深浅色切换，" +
        "无模式或目录交互；电量为示例，可返回支持区。",
    "native_battery_preview" to "自有：小米系统官方「电池」2×2的静态布局示意；" +
        "以现行MAML四槽几何和补丁线条图标展示左右耳、充电盒与手机，不是HyperPods App小组件；不触发修复或桌面操作。",
    "home" to "Apple：沿用现有控件和分体电量布局；按日常动作组织状态、聆听模式、恢复与分组入口。",
    "device" to "Apple：将耳机名称、型号、序列号和固件集中到设备信息页；重命名需当前控制会话就绪。",
    "version" to "Apple：官方「关于」段里的「版本」是导航行（右侧显示固件版本，如 9A348）—— 依据：ipad-02。" +
        "官方那一页的内容不在这批参考图里，我们只放固件版本行（登记 OI-H20，不猜）",
    "a11y" to "Apple：按下速度、按住时长、单耳降噪与提示声音量；听力健康包含对话增强、听力保护及听力辅助，轻扫音量已迁到手势。",
    "gestures" to "Apple：按住耳机、音量轻扫与等待时间；自有按压次数映射按用途归组，头部动作放入实验功能。",
    "head_gestures" to "自有：头部动作的本机设置、动作映射、通知与锁屏偏好、服务状态及限时体验；默认关闭，可离线编辑。",
    "sounds" to "Apple：用户 2026-11-17 录屏的音频与路径；个性化音量、对话感知、均衡器，随后为人耳检测、麦克风、入睡暂停与充电盒声音。",
    "eq" to "Apple：自定义均衡器（推荐 / 自定义 + 三点曲线）—— 依据：apple.com 官方图 apple-eq-official.jpg 与 ipad-08。" +
        "官方那张「试听卡」需要无权分发的音频或通知使用权，决定不做（OI-H16 已收口）",
    "about" to "自有：HyperPods 版本、作者与项目链接和可预览的本机偏好转移；官方电池组件修复已迁入检测与修复。",
    "hha" to "Apple：听力辅助的二级页（助听器开关 + 轻扫调节环境声放大）—— 依据：官方听力健康截图 + 120992。" +
        "第二行是协议 0x2F（HPS Gain Swipe，轻扫耳机柄调节环境声放大），2026-10-15 从「手势」页挪来：" +
        "它属于助听那一套，不属于控制手势（按真实用途归类，见 nativeui30 记录）",
    "hpp" to "Apple：听力保护的二级页 —— 依据：官方听力健康截图 + 120850",
    "calls" to "自有：通话与语音；自动接听、通话静音控制和语音助手提示按用途归组，麦克风已归回音频与路径。",
    "presentation" to "自有：开盖弹窗、超级岛电量和对端播放超级岛；统一管理系统显示，系统增强状态页仍独立。",
    "connect" to "自有：选择已配对 AirPods 并核实型号、自动连接与双设备连接；有限 BLE 观察提供身份验证后的电量估值。",
    "find" to "Apple：查找（官方主页有这一行，位置见 ipad-02）。页内容是自有的" +
        "（Apple 把「播放声音」放在「查找」App 里，设置页那一页的内容不在这批参考图里）",
    "battery" to "Apple：优化电池充电；同卡保留本机低电量提醒扩展。充电盒声音归音频，弹窗与超级岛归系统显示。",
    "lab" to "自有：真实检测与修复；读取连接、权限、服务和系统增强。官方组件只在确认 Root 读取后检查，修复与桌面重启另行确认。"
)

/** 页面 key → 布局文件（与 MainActivity.PAGES 同一命名习惯，测试按 layout 目录反查）。 */
internal fun appPageKeyOf(layoutFileName: String): String? =
    layoutFileName.removePrefix("page_").removeSuffix(".xml").takeIf { layoutFileName.startsWith("page_") }
