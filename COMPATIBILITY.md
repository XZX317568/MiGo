# 兼容性 · 2026-12-30（v0.3.0-preview）

**实测组合仅限 Redmi Turbo 4 Pro + HyperOS 4 + AirPods Pro 2（A3049）（小米 Root + LSPosed）。** 免 Root 基础档、非小米 Root 档、同代其他编号、其他手机和系统版本均待社区实测。即使在此组合上，充电盒播放声音等实验功能也可能受固件影响。

下表来自 `hyperpods-bridge/app/src/main/java/me/hyperpods/bridge/protocol/AirPodsModel.kt`。按苹果官方规格预适配 10 款、29 个型号，不含 Max/Beats。型号识别、显示控制项、耳机实际响应是三件事。

| 款式 | 型号编号 | 验证情况 |
| --- | --- | --- |
| AirPods 1 | A1523、A1722 | 待实测 |
| AirPods 2 | A2032、A2031 | 待实测 |
| AirPods 3 | A2565、A2564 | 待实测 |
| AirPods 4 | A3053、A3050、A3054 | 待实测 |
| AirPods 4 降噪版 | A3056、A3055、A3057 | 待实测 |
| AirPods 5 | A3531、A3532、A3533 | 待实测 |
| AirPods 5 无线充电盒版 | A3439、A3440、A3441 | 待实测 |
| AirPods Pro 1 | A2084、A2083 | 待实测 |
| AirPods Pro 2 | A2931、A2699、A2698、A3047、A3048、**A3049** | 仅 A3049 实测 |
| AirPods Pro 3 | A3063、A3064、A3065 | 待实测 |

[提交实测结果](CONTRIBUTING.md)时，请用 A 开头的型号编号，不要提供设备序列号。
