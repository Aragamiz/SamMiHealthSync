# SamMiHealthSync

三星健康（Samsung Health）与小米运动健康（Mi Health）双向按类数据互通 LSPosed 模块（健康数据纯本地离线同步，仅「检查更新」访问 GitHub Releases 公开接口）。

## 主要功能

- **按数据类型独立选择同步方向**（默认全部关闭，可分别设为 `关闭` / `三星 → 小米` / `小米 → 三星` / `双向同步`）：
  - 步数与热量、心率、血氧、压力、睡眠与分期、活动/站立/楼层、体重与体成分（小米体脂秤等）、运动记录（跑步/步行/骑行/游泳/训练等双向同步）
- **小米端虚拟手表设备**：支持在小米运动健康中虚拟 `Galaxy Watch` 数据源（可自定义名称，数据源模式不耗电）
- **双向防循环与幂等去重**：双端各自标记虚拟设备来源并互相过滤，重复同步不产生重复数据
- **暗色跟随 + 莫奈动态取色**、初次使用引导、GitHub 更新检查、一键日志导出、轻量 `JobScheduler` 可选定时同步

## 使用说明

1. 确认三星健康（`com.sec.android.app.shealth`）版本为 **`7.00.x` 及以上**（已实测 `7.00.6.012`；旧版 `6.30.x` 如 `6.30.5.106` 会因缺少 `com.samsung.android.database.sqlite.SQLiteDatabase` 导致同步失败）；
2. 在 LSPosed 中启用本模块（已声明静态作用域：`com.sec.android.app.shealth`、`com.mi.health`、`io.github.aragamiz.sammihealthsync`），强停/重启两款健康 App；
3. 在 KernelSU / Magisk 中授予本应用 Root 权限；
4. 打开 `SamMiHealthSync`，为所需数据选择同步方向后点击「探测双端通道」→「立即执行双向同步」。

源码与问题反馈：[Aragamiz/SamMiHealthSync](https://github.com/Aragamiz/SamMiHealthSync)
